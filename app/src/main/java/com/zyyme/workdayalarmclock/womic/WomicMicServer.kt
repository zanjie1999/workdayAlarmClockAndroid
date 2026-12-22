package com.zyyme.workdayalarmclock.womic

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.xiaozhi.ConcentusOpusCodec
import com.zyyme.workdayalarmclock.xiaozhi.OpusEncoderApi
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiChime
import com.zyyme.workdayalarmclock.xiaozhi.wake.VoiceWakeBridge
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * WO Mic 手机端兼容服务：官方 PC 客户端 + 虚拟声卡驱动照常用，手机侧改成我们实现。
 *
 * 协议来自社区逆向，全部明文、大端：
 * - TCP 8125 控制通道，帧格式 [1B cmd][4B BE len][payload]
 *   - 0x65 版本检查  -> 回 65 00000002 00 04
 *   - 0x66 编码配置  -> payload [codec][rateIdx][客户端 UDP 端口 4B]，回 66 00000001 00
 *   - 0x67 开始采集  -> 回 67 00000001 00，开始往客户端 UDP 端口发音频
 *   - 0x68 停止采集
 *   - 0x69 心跳，无应答，只重置超时
 * - UDP 音频（手机 -> 电脑）：11 字节头 [04 00][len 2B = 总长-4][seq 2B][时间戳 4B][05] + 裸 Opus 包
 *
 * 麦克风策略：
 * - 小智自己的采集（待机唤醒 / 会话）在跑时，直接从它的采集线程旁路拿 PCM（同一份处理后的音频）；
 * - 没有任何小智采集时（比如语音唤醒没开、也没在对话），用「WoMic麦克风设置」里的
 *   麦克风配置（功能开关 / 麦克风降噪 / 自动增益 / AI降噪，不是小智那套配置）临时开一个兜底；
 * - 小智要开麦前先调 [yieldMicForXiaozhiCapture] 把兜底麦让出来，小智采集结束后自动接回。
 *
 * 采样率 / Opus 带宽：
 * - 小智采集被旁路时是它自己的 16kHz PCM，直接按 16k Opus 编码（8kHz 带宽）；
 * - 兜底采集默认 48kHz，直接按 48k Opus 编码（叮咚Play 麦克风只能 16k，走 16k 兜底）；
 *   开了 AI 降噪时兜底也走 16k（GTCRN 只支持 16k），同样按 16k 编码
 * - 流中途切换源就换对应编码器，seq/时间戳连续，PC 端 Opus 解码器可无缝切带宽。
 *
 * 发送节拍自适应：
 * - 采集本身匀速 20ms 一帧时，确认后直接「收到就发」，不加预缓冲、不加人工延迟；
 * - 采集攒一批再吐（比如 cht_mrd 每 ~120ms 吐 6 帧）时，按测到的空窗大小动态攒缓冲，再按 20ms 左右节拍发。
 */
object WomicMicServer {

    const val DEFAULT_PORT = 8125

    /** 与 WO Mic 官方手机端蓝牙 RFCOMM 服务保持一致 */
    private const val BLUETOOTH_SERVICE_NAME = "WO Mic"
    private const val BLUETOOTH_UUID = "40F1F754-0B2F-4FCE-8B63-7C94A806A121"

    /** TCP Socket / 蓝牙 RFCOMM Socket 的统一抽象：控制帧与音频帧共用一条流 */
    private class ClientConnection(
        val input: InputStream,
        val output: OutputStream,
        val ip: InetAddress?,
        val isBluetooth: Boolean,
        private val closeable: Closeable
    ) : Closeable by closeable {
        companion object {
            fun fromSocket(socket: Socket) = ClientConnection(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                ip = socket.inetAddress,
                isBluetooth = false,
                closeable = socket
            )

            fun fromBluetooth(socket: BluetoothSocket) = ClientConnection(
                input = socket.inputStream,
                output = socket.outputStream,
                ip = null,
                isBluetooth = true,
                closeable = socket
            )
        }
    }

    /** 小智采集旁路：16kHz，20ms = 320 样本，按 16k Opus 编码 */
    private const val TAP_RATE = 16000
    private const val TAP_FRAME_SAMPLES = 320
    private const val TAP_BITRATE = 24000

    /** 兜底采集：48kHz，20ms = 960 样本，按 48k Opus 编码 */
    private const val FALLBACK_RATE = 48000
    private const val FALLBACK_FRAME_SAMPLES = 960
    private const val FALLBACK_BITRATE = 48000
    private const val OPUS_COMPLEXITY = 2

    private const val FRAME_MS = 20

    /**
     * 突发采集的发送平滑参数。
     *
     * 这台机器（cht_mrd）的 AudioRecord 一次会吐出约 120ms 的数据（6 个 20ms 帧），
     * 拿到就发会变成「6 包瞬间发完 -> 静默 100ms」的突发流，电脑端小抖动缓冲顶不住就断断续续。
     * 判定为突发后：按观测空窗算预缓冲，再按 20ms 左右的节拍一帧一帧发；
     * 队列高低水位再微调节拍，跟上采集时钟的轻微快慢。匀速采集则走 MODE_SMOOTH 直通，不占这份延迟。
     */
    private const val LOW_WATER_FRAMES = 6
    private const val HIGH_WATER_FRAMES = 16
    private const val FRAME_INTERVAL_NS = 20_000_000L
    private const val CATCHUP_INTERVAL_NS = 17_500_000L
    private const val RELAX_INTERVAL_NS = 21_500_000L

    // ---- 自适应延迟：匀速采集直接转发，突发采集才预缓冲+节拍 ----
    private const val MODE_DIRECT = 1
    private const val MODE_BURSTY = 2
    /** 帧间到达间隔超过这个值就认为采集在「攒一批再吐」（正常匀速抖动 20ms 上下，远小于它） */
    private const val BURST_GAP_THRESHOLD_NS = 60_000_000L
    /** 统计帧间到达间隔的滑动窗口 */
    private const val GAP_HISTORY_SIZE = 12

    /** 发送队列上限：40 帧 = 800ms，满了丢最旧的 */
    private const val MAX_QUEUED_FRAMES = 40

    /** 官方手机端是 5 秒没收到心跳就停采，这里稍微放宽一点 */
    private const val HEARTBEAT_TIMEOUT_MS = 6000L

    /** 小智换采集实例（待机->会话）时给兜底采集的抑制/延迟，避免来回抢麦 */
    private const val YIELD_SUPPRESS_MS = 1500L
    private const val FALLBACK_AFTER_XIAOZHI_MS = 300L

    private const val HEADER_SIZE = 11

    private val protoLock = Any()
    private val micLock = Any()

    @Volatile
    private var running = false
    private var appContext: Context? = null
    private var logSink: (String) -> Unit = {}

    // ---- TCP 服务 ----
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    // ---- 蓝牙 RFCOMM 服务 ----
    @Volatile
    private var bluetoothEnabled = false
    private var bluetoothServerSocket: BluetoothServerSocket? = null
    private var bluetoothAcceptThread: Thread? = null

    /** 当前客户端（TCP 或蓝牙），protoLock 保护 */
    private var clientConnection: ClientConnection? = null

    // ---- 当前客户端会话状态（protoLock 保护） ----
    @Volatile
    private var clientIp: InetAddress? = null
    @Volatile
    private var clientUdpPort = 0
    @Volatile
    private var streaming = false
    @Volatile
    private var streamGen = 0
    @Volatile
    private var heartbeatDeadline = 0L
    private var udpSocket: DatagramSocket? = null

    /** 一帧 20ms PCM 连同它的采样率（16000 或 48000），发送线程按采样率选编码器 */
    private class PcmFrame(val samples: ShortArray, val sampleRate: Int)

    /** 采集线程 -> 发送线程的 20ms 帧队列 */
    private val pcmQueue = ArrayBlockingQueue<PcmFrame>(MAX_QUEUED_FRAMES)
    /** 把任意长度的采集回调拼成整帧（320@16k 或 960@48k） */
    private val assembleLock = Any()
    private val carry = ShortArray(FALLBACK_FRAME_SAMPLES)
    private var carryLen = 0
    private var carryRate = 0

    // ---- 兜底采集与麦克风协调（micLock 保护） ----
    private var ctrlThread: HandlerThread? = null
    private var ctrlHandler: Handler? = null
    private var fallbackCapture: WomicAudioCapture? = null
    private var xiaozhiCaptureCount = 0
    private var suppressFallbackUntil = 0L
    private var savedAudioMode = AudioManager.MODE_INVALID
    private var savedSpeakerphone: Boolean? = null

    private val fallbackStartRunnable = Runnable { startFallbackIfNeeded() }

    // ---------------------------------------------------------------- 启停

    fun start(
        context: Context,
        port: Int = DEFAULT_PORT,
        bluetooth: Boolean = false,
        log: (String) -> Unit = {}
    ) {
        val alreadyRunning = synchronized(protoLock) {
            logSink = log
            if (running) {
                true
            } else {
                appContext = context.applicationContext
                running = true
                bluetoothEnabled = bluetooth
                false
            }
        }
        if (alreadyRunning) {
            setBluetoothEnabled(bluetooth)
            return
        }
        val thread = HandlerThread("womic-ctrl").apply { start() }
        ctrlThread = thread
        ctrlHandler = Handler(thread.looper)
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            synchronized(protoLock) { serverSocket = server }
            log("WoMic：请用WoMic官方的电脑客户端USB或Wi-Fi模式连接左上角IP，端口$port")
            acceptThread = Thread({ acceptLoop(server) }, "womic-accept").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            log("WoMic麦克风服务启动失败：${e.message}")
            stop()
            return
        }
        if (bluetooth) startBluetooth()
    }

    /** 蓝牙连接服务开关变化时动态启停 RFCOMM 监听，不影响 TCP 8125 */
    fun setBluetoothEnabled(enabled: Boolean) {
        val changed = synchronized(protoLock) {
            if (!running || bluetoothEnabled == enabled) return
            bluetoothEnabled = enabled
            true
        }
        if (changed) {
            if (enabled) startBluetooth() else stopBluetooth()
        }
    }

    private fun startBluetooth() {
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (e: Exception) {
            log("WoMic：蓝牙不可用 ${e.message}")
            return
        }
        if (adapter == null || !adapter.isEnabled) {
            log("WoMic：蓝牙未开启，蓝牙连接服务未启动")
            return
        }
        val server = try {
            adapter.listenUsingRfcommWithServiceRecord(
                BLUETOOTH_SERVICE_NAME,
                UUID.fromString(BLUETOOTH_UUID)
            )
        } catch (e: Exception) {
            log("WoMic：蓝牙 RFCOMM 监听启动失败 ${e.message}")
            return
        }
        synchronized(protoLock) {
            if (!running || !bluetoothEnabled) {
                closeQuietly(server)
                return
            }
            bluetoothServerSocket = server
        }
        log("WoMic：蓝牙连接服务已启动，如果找不到设备请重新配对一次蓝牙并重启一次电脑端")
        bluetoothAcceptThread = Thread({
            while (running && bluetoothEnabled) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                if (!running || !bluetoothEnabled) {
                    closeQuietly(socket)
                    break
                }
                val connection = try {
                    ClientConnection.fromBluetooth(socket)
                } catch (e: Exception) {
                    log("WoMic：蓝牙连接打开流失败 ${e.message}")
                    closeQuietly(socket)
                    continue
                }
                attachClient(connection)
            }
        }, "womic-bt-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopBluetooth() {
        val server = synchronized(protoLock) {
            val current = bluetoothServerSocket
            bluetoothServerSocket = null
            current
        }
        closeQuietly(server)
        bluetoothAcceptThread = null
        val btClient = synchronized(protoLock) {
            val current = clientConnection
            if (current != null && current.isBluetooth) {
                clientConnection = null
                streaming = false
                streamGen++
                resetPcmBuffer()
                clientIp = null
                clientUdpPort = 0
                current
            } else {
                null
            }
        }
        if (btClient != null) {
            closeQuietly(btClient)
            stopFallback()
            log("WoMic：蓝牙连接服务已停止")
        }
    }

    fun stop() {
        var wasRunning: Boolean
        var server: ServerSocket? = null
        var client: ClientConnection? = null
        var btServer: BluetoothServerSocket? = null
        synchronized(protoLock) {
            wasRunning = running
            if (!wasRunning) return
            running = false
            bluetoothEnabled = false
            streaming = false
            streamGen++
            resetPcmBuffer()
            server = serverSocket
            serverSocket = null
            btServer = bluetoothServerSocket
            bluetoothServerSocket = null
            client = clientConnection
            clientConnection = null
            closeQuietly(server)
            closeQuietly(btServer)
            closeQuietly(client)
            closeUdpLocked()
            clientIp = null
            clientUdpPort = 0
        }
        stopFallback()
        val handler = ctrlHandler
        handler?.removeCallbacksAndMessages(null)
        ctrlHandler = null
        ctrlThread?.quitSafely()
        ctrlThread = null
        if (wasRunning) log("WoMic麦克风服务已停止")
        appContext = null
        logSink = {}
        acceptThread = null
        bluetoothAcceptThread = null
    }

    // ---------------------------------------------------------------- 控制通道

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                break
            }
            if (!running) {
                closeQuietly(socket)
                break
            }
            attachClient(ClientConnection.fromSocket(socket))
        }
    }

    private fun attachClient(connection: ClientConnection) {
        val old = synchronized(protoLock) {
            val previous = clientConnection
            clientConnection = connection
            clientIp = connection.ip
            clientUdpPort = 0
            streaming = false
            streamGen++
            resetPcmBuffer()
            previous
        }
        if (old != null) {
            closeQuietly(old)
            log("WoMic：新的客户端接入，已断开旧连接")
        }
        stopFallback()
        log("WoMic：${if (connection.isBluetooth) "蓝牙" else "电脑"}客户端已连接 ${connection.ip?.hostAddress.orEmpty()}")
        Thread({ clientLoop(connection) }, "womic-client").apply {
            isDaemon = true
            start()
        }
    }

    private fun clientLoop(connection: ClientConnection) {
        try {
            val input = DataInputStream(BufferedInputStream(connection.input))
            while (running) {
                val cmd = input.read()
                if (cmd < 0) break
                val lenBytes = ByteArray(4)
                input.readFully(lenBytes)
                val len = ((lenBytes[0].toInt() and 0xFF) shl 24) or
                        ((lenBytes[1].toInt() and 0xFF) shl 16) or
                        ((lenBytes[2].toInt() and 0xFF) shl 8) or
                        (lenBytes[3].toInt() and 0xFF)
                if (len < 0 || len > 64 * 1024) {
                    log("WoMic：收到非法控制帧长度 $len")
                    break
                }
                val payload = ByteArray(len)
                if (len > 0) input.readFully(payload)
                handleCommand(connection, cmd, payload)
            }
        } catch (e: Exception) {
            if (running) {
                log("WoMic：客户端读取异常 ${e.message}")
            }
        } finally {
            closeQuietly(connection)
            onClientClosed(connection)
        }
    }

    private fun handleCommand(connection: ClientConnection, cmd: Int, payload: ByteArray) {
        when (cmd) {
            0x65 -> {
                log("WoMic：客户端版本检查")
                sendReply(connection, 0x65, byteArrayOf(0x00, 0x04))
            }

            0x66 -> {
                if (payload.size < 6) {
                    log("WoMic：0x66 配置长度不对 ${payload.size}")
                    sendReply(connection, 0x66, byteArrayOf(0x00))
                    return
                }
                val codec = payload[0].toInt() and 0xFF
                val rateIdx = payload[1].toInt() and 0xFF
                val port = ((payload[2].toInt() and 0xFF) shl 24) or
                        ((payload[3].toInt() and 0xFF) shl 16) or
                        ((payload[4].toInt() and 0xFF) shl 8) or
                        (payload[5].toInt() and 0xFF)
                synchronized(protoLock) {
                    if (clientConnection === connection) {
                        clientIp = connection.ip
                        clientUdpPort = port
                    }
                }
                log("WoMic：编码配置 codec=$codec 采样率档=$rateIdx 客户端UDP端口=$port")
                sendReply(connection, 0x66, byteArrayOf(0x00))
            }

            0x67 -> {
                // USB / 蓝牙模式下音频和 0x67 回复共用连接，先回包再启动发送，避免音频帧抢在回复前面
                sendReply(connection, 0x67, byteArrayOf(0x00))
                val started = startStreaming()
                if (started) {
                    log("WoMic：开始采集并发送音频")
                    playConnectedChime()
                }
            }

            0x68 -> {
                stopStreaming("电脑端停止采集")
            }

            0x69 -> {
                synchronized(protoLock) {
                    heartbeatDeadline = SystemClock.elapsedRealtime() + HEARTBEAT_TIMEOUT_MS
                }
            }

            else -> {
                log("WoMic：忽略未知指令 0x${Integer.toHexString(cmd)}（长度 ${payload.size}）")
            }
        }
    }

    private fun sendReply(connection: ClientConnection, cmd: Int, payload: ByteArray) {
        val frame = ByteArray(5 + payload.size)
        frame[0] = cmd.toByte()
        val len = payload.size
        frame[1] = (len ushr 24).toByte()
        frame[2] = (len ushr 16).toByte()
        frame[3] = (len ushr 8).toByte()
        frame[4] = len.toByte()
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, frame, 5, payload.size)
        try {
            synchronized(connection) {
                connection.output.write(frame)
                connection.output.flush()
            }
        } catch (e: Exception) {
            if (running) log("WoMic：回复指令 0x${Integer.toHexString(cmd)} 失败 ${e.message}")
        }
    }

    private fun onClientClosed(connection: ClientConnection) {
        val wasCurrent = synchronized(protoLock) {
            if (clientConnection === connection) {
                clientConnection = null
                true
            } else {
                false
            }
        }
        if (wasCurrent) {
            stopStreaming("电脑客户端断开")
            log("WoMic：${if (connection.isBluetooth) "蓝牙" else "电脑"}客户端已断开")
        }
    }

    private fun playConnectedChime() {
        val ctx = appContext ?: return
        try {
            XiaozhiChime.playWomicConnected(ctx) { message -> log("WoMic：$message") }
        } catch (e: Exception) {
            log("WoMic：连接提示音播放失败 ${e.message}")
        }
    }

    // ---------------------------------------------------------------- UDP 音频发送

    private fun ensureUdpLocked(): DatagramSocket? {
        udpSocket?.let { if (!it.isClosed) return it }
        val created = try {
            // 尽量占用 8125，跟官方一致（TCP 和 UDP 端口互不冲突）
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(DEFAULT_PORT))
            }
        } catch (e: Exception) {
            try {
                DatagramSocket()
            } catch (e2: Exception) {
                null
            }
        }
        if (created == null) log("WoMic：UDP 端口创建失败")
        udpSocket = created
        return created
    }

    private fun closeUdpLocked() {
        try {
            udpSocket?.close()
        } catch (ignored: Exception) {
        }
        udpSocket = null
    }

    private fun startStreaming(): Boolean {
        synchronized(protoLock) {
            if (!running) return false
            if (clientConnection == null) return false
            val ip = clientIp
            val port = clientUdpPort
            // 0x66 上报端口为 0 是 USB / 蓝牙模式：音频直接走控制连接，不需要 UDP socket
            if (port > 0 && (ip == null || ensureUdpLocked() == null)) return false
            resetPcmBuffer()
            streamGen++
            val gen = streamGen
            streaming = true
            heartbeatDeadline = SystemClock.elapsedRealtime() + HEARTBEAT_TIMEOUT_MS
            Thread({ senderLoop(gen) }, "womic-sender").apply {
                isDaemon = true
                start()
            }
        }
        scheduleFallback(0)
        return true
    }

    private fun stopStreaming(reason: String) {
        val changed = synchronized(protoLock) {
            if (!streaming) {
                false
            } else {
                streaming = false
                streamGen++
                resetPcmBuffer()
                true
            }
        }
        if (changed) {
            log("WoMic：停止发送音频（$reason）")
            stopFallback()
        }
    }

    private fun senderLoop(gen: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        // 16k 帧用 16k 编码器、48k 帧用 48k 编码器，不重采样、不强制带宽，交给 Opus 按输入采样率自动选
        var encoder16: OpusEncoderApi? = null
        var encoder48: OpusEncoderApi? = null
        var seq = 0
        var tsMs = 0
        var sendWarned = false
        var nextSendNs = 0L
        var primed = false
        var mode = MODE_DIRECT
        var pending: PcmFrame? = null
        try {
            fun emit(frame: PcmFrame) {
                val samples = frame.samples
                val encoder = if (frame.sampleRate == FALLBACK_RATE) {
                    encoder48 ?: ConcentusOpusCodec.createEncoder(
                        sampleRate = FALLBACK_RATE,
                        channels = 1,
                        bitrate = FALLBACK_BITRATE,
                        complexity = OPUS_COMPLEXITY
                    ).also { encoder48 = it }
                } else {
                    encoder16 ?: ConcentusOpusCodec.createEncoder(
                        sampleRate = TAP_RATE,
                        channels = 1,
                        bitrate = TAP_BITRATE,
                        complexity = OPUS_COMPLEXITY
                    ).also { encoder16 = it }
                }
                val opus = encoder.encode(samples, 0, samples.size)
                if (opus != null && opus.isNotEmpty()) {
                    if (sendAudioPacket(gen, opus, seq, tsMs)) {
                        seq = (seq + 1) and 0xFFFF
                        tsMs += FRAME_MS
                    } else if (!sendWarned && isStreaming(gen)) {
                        sendWarned = true
                        log("WoMic：UDP 音频发送失败，请检查网络")
                    }
                }
            }

            while (isStreaming(gen)) {
                if (mode == MODE_DIRECT) {
                    // 默认直接转发（匀速采集：收到就发，不预缓冲不加延迟）。
                    // 一旦观测到采集出现 >60ms 的帧间空窗，立刻转突发模式，从这批开始攒缓冲。
                    if (readArrivalStats().maxGapNs > BURST_GAP_THRESHOLD_NS) {
                        mode = MODE_BURSTY
                        primed = false
                        continue
                    }
                    var frame = pending
                    pending = null
                    if (frame == null) {
                        frame = try {
                            pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            return
                        }
                    }
                    if (frame == null) {
                        if (checkHeartbeat(gen)) return
                        continue
                    }
                    // 等帧期间统计可能刚更新（新一批的第一帧）：先别直接发，保留它，转突发模式
                    if (readArrivalStats().maxGapNs > BURST_GAP_THRESHOLD_NS) {
                        pending = frame
                        mode = MODE_BURSTY
                        primed = false
                        continue
                    }
                    emit(frame)
                    if (checkHeartbeat(gen)) return
                    continue
                }

                // MODE_BURSTY：先攒按观测空窗动态算出来的预缓冲，再按 20ms 左右节拍一帧一帧发
                if (!primed) {
                    val need = requiredPrebufferFrames(readArrivalStats().maxGapNs)
                    val backlog = pcmQueue.size + (if (pending != null) 1 else 0)
                    if (backlog < need) {
                        if (checkHeartbeat(gen)) return
                        try {
                            Thread.sleep(10L)
                        } catch (e: InterruptedException) {
                            return
                        }
                        continue
                    }
                    primed = true
                    nextSendNs = System.nanoTime()
                }
                val now = System.nanoTime()
                if (now < nextSendNs) {
                    // 两帧之间只睡到下一帧的发送时刻，期间采集线程继续往队列补数据
                    LockSupport.parkNanos(nextSendNs - now)
                    if (!isStreaming(gen)) return
                    if (checkHeartbeat(gen)) return
                    continue
                }
                var starved = false
                var frame = pending
                pending = null
                if (frame == null) {
                    frame = pcmQueue.poll()
                    if (frame == null) {
                        // 缓冲偶尔见底：等下一帧，并让节拍从当前时间重新起算，不补发突发
                        frame = try {
                            pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            return
                        } ?: continue
                        starved = true
                    }
                }
                emit(frame)

                val backlog = pcmQueue.size
                val intervalNs = when {
                    backlog >= HIGH_WATER_FRAMES -> CATCHUP_INTERVAL_NS
                    backlog <= LOW_WATER_FRAMES -> RELAX_INTERVAL_NS
                    else -> FRAME_INTERVAL_NS
                }
                val after = System.nanoTime()
                nextSendNs = if (starved) {
                    after + intervalNs
                } else {
                    val scheduled = nextSendNs + intervalNs
                    // 线程被系统卡久了就重新对时，避免后面连发
                    if (after - scheduled > 60_000_000L) after + intervalNs else scheduled
                }
                if (checkHeartbeat(gen)) return
            }
        } finally {
            encoder16?.release()
            encoder48?.release()
        }
    }

    private fun isStreaming(gen: Int): Boolean =
        running && streaming && streamGen == gen

    private fun checkHeartbeat(gen: Int): Boolean {
        val expired = synchronized(protoLock) {
            if (!running || !streaming || streamGen != gen) return true
            SystemClock.elapsedRealtime() > heartbeatDeadline
        }
        if (!expired) return false
        val stopped = synchronized(protoLock) {
            if (!streaming || streamGen != gen) {
                false
            } else {
                streaming = false
                streamGen++
                resetPcmBuffer()
                true
            }
        }
        if (stopped) {
            log("WoMic：${HEARTBEAT_TIMEOUT_MS / 1000} 秒未收到客户端心跳，停止发送音频")
            scheduleFallbackStop()
        }
        return true
    }

    private fun sendAudioPacket(gen: Int, opus: ByteArray, seq: Int, tsMs: Int): Boolean {
        val total = HEADER_SIZE + opus.size
        val packet = ByteArray(total)
        packet[0] = 0x04
        packet[1] = 0x00
        val lenField = total - 4
        packet[2] = (lenField ushr 8).toByte()
        packet[3] = lenField.toByte()
        packet[4] = (seq ushr 8).toByte()
        packet[5] = seq.toByte()
        packet[6] = (tsMs ushr 24).toByte()
        packet[7] = (tsMs ushr 16).toByte()
        packet[8] = (tsMs ushr 8).toByte()
        packet[9] = tsMs.toByte()
        packet[10] = 0x05
        System.arraycopy(opus, 0, packet, HEADER_SIZE, opus.size)
        val ip: InetAddress?
        val port: Int
        val udp: DatagramSocket?
        val conn: ClientConnection?
        synchronized(protoLock) {
            if (!running || !streaming || streamGen != gen) return false
            ip = clientIp
            port = clientUdpPort
            udp = udpSocket
            conn = clientConnection
        }
        return try {
            if (port == 0) {
                // USB / 蓝牙模式：音频帧直接写进同一条控制连接
                val active = conn ?: return false
                synchronized(active) {
                    active.output.write(packet)
                    active.output.flush()
                }
            } else {
                val dest = ip ?: return false
                val sock = udp ?: return false
                sock.send(DatagramPacket(packet, total, dest, port))
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- PCM 入口

    /** 小智的采集线程每 20ms 调一次（16k PCM），只做拷贝入队，不能阻塞 */
    fun onXiaozhiPcm(samples: ShortArray, length: Int) {
        enqueuePcm(samples, length, TAP_RATE)
    }

    /** WO Mic 兜底采集线程每 20ms 调一次（48k；叮咚Play 16k） */
    private fun onFallbackPcm(samples: ShortArray, length: Int, sampleRate: Int) {
        enqueuePcm(samples, length, sampleRate)
    }

    private fun enqueuePcm(samples: ShortArray, length: Int, sampleRate: Int) {
        if (!streaming || length <= 0) return
        val srcFrameSamples = if (sampleRate == FALLBACK_RATE) FALLBACK_FRAME_SAMPLES else TAP_FRAME_SAMPLES
        synchronized(assembleLock) {
            if (!streaming) return
            if (carryRate != sampleRate) {
                carryRate = sampleRate
                carryLen = 0
            }
            var i = 0
            while (i < length) {
                val take = minOf(srcFrameSamples - carryLen, length - i)
                System.arraycopy(samples, i, carry, carryLen, take)
                i += take
                carryLen += take
                if (carryLen == srcFrameSamples) {
                    carryLen = 0
                    val frame = ShortArray(srcFrameSamples)
                    System.arraycopy(carry, 0, frame, 0, srcFrameSamples)
                    noteFrameArrivalLocked(sampleRate, System.nanoTime())
                    val pcmFrame = PcmFrame(frame, sampleRate)
                    if (!pcmQueue.offer(pcmFrame)) {
                        pcmQueue.poll()
                        pcmQueue.offer(pcmFrame)
                    }
                }
            }
        }
    }

    /** 清空发送队列和拼帧残余（调用方已持有 protoLock） */
    private fun resetPcmBuffer() {
        pcmQueue.clear()
        synchronized(assembleLock) {
            carryLen = 0
            carryRate = 0
            statFrames = 0L
            statFirstNs = 0L
            statLastNs = 0L
            statRate = 0
            gapCount = 0
            gapIndex = 0
        }
    }

    // ---- 采集到达节奏统计（都在 assembleLock 里） ----

    private class ArrivalStats(
        val frames: Long,
        val firstNs: Long,
        val lastNs: Long,
        val maxGapNs: Long
    )

    private var statFrames = 0L
    private var statFirstNs = 0L
    private var statLastNs = 0L
    private var statRate = 0
    private val gapRing = LongArray(GAP_HISTORY_SIZE)
    private var gapIndex = 0
    private var gapCount = 0

    private fun noteFrameArrivalLocked(sampleRate: Int, arrivalNs: Long) {
        if (statRate != sampleRate) {
            statRate = sampleRate
            statFrames = 0L
            statFirstNs = 0L
            statLastNs = 0L
            gapCount = 0
            gapIndex = 0
        }
        if (statFrames > 0L) {
            val gap = arrivalNs - statLastNs
            if (gap in 0..1_000_000_000L) {
                gapRing[gapIndex] = gap
                gapIndex = (gapIndex + 1) % GAP_HISTORY_SIZE
                if (gapCount < GAP_HISTORY_SIZE) gapCount++
            }
        }
        if (statFrames == 0L) statFirstNs = arrivalNs
        statFrames++
        statLastNs = arrivalNs
    }

    private fun readArrivalStats(): ArrivalStats = synchronized(assembleLock) {
        var maxGap = 0L
        for (i in 0 until gapCount) {
            if (gapRing[i] > maxGap) maxGap = gapRing[i]
        }
        ArrivalStats(statFrames, statFirstNs, statLastNs, maxGap)
    }

    /**
     * 突发模式下要攒多少帧才开播：按观测到的最大到达间隔（空窗时长）换算成帧数，再多留 3 帧余量。
     * 例：测到 106ms 空窗 → ceil(106/20)+3 = 9 帧（180ms）；154ms → 11 帧（220ms）。
     */
    private fun requiredPrebufferFrames(maxGapNs: Long): Int {
        val gapFrames = ((maxGapNs + FRAME_INTERVAL_NS - 1) / FRAME_INTERVAL_NS).toInt()
        return (gapFrames + 3).coerceIn(8, 16)
    }

    // ---------------------------------------------------------------- 与采集生命周期的协调

    /** 小智的 [XiaozhiAudioCapture] 开始/结束采集时通知，用来记有几个小智采集在跑 */
    fun onXiaozhiCaptureStarted() {
        synchronized(micLock) {
            xiaozhiCaptureCount++
            ctrlHandler?.removeCallbacks(fallbackStartRunnable)
            val current = fallbackCapture
            fallbackCapture = null
            if (current != null) {
                current.stop()
                log("WoMic：小智开始采集，暂停兜底采集")
            }
            restoreFallbackAudioModeLocked()
        }
    }

    fun onXiaozhiCaptureEnded() {
        val last = synchronized(micLock) {
            if (xiaozhiCaptureCount > 0) xiaozhiCaptureCount--
            xiaozhiCaptureCount <= 0
        }
        if (last) scheduleFallback(FALLBACK_AFTER_XIAOZHI_MS)
    }

    /**
     * 小智马上要开自己的采集（待机唤醒 / 会话）时先调这里：
     * 同步停掉并交出兜底采集的 AudioRecord，否则真机上两个 AudioRecord 会打架。
     */
    fun yieldMicForXiaozhiCapture() {
        if (!running) return
        synchronized(micLock) {
            ctrlHandler?.removeCallbacks(fallbackStartRunnable)
            suppressFallbackUntil = SystemClock.elapsedRealtime() + YIELD_SUPPRESS_MS
            val current = fallbackCapture
            fallbackCapture = null
            if (current != null) {
                current.stop()
                log("WoMic：小智要用麦克风，暂停兜底采集")
            }
            restoreFallbackAudioModeLocked()
        }
        // 万一小智这次没开成采集（没权限/插件没装等），抑制期过后自动把兜底麦接回来
        scheduleFallback(YIELD_SUPPRESS_MS + 100L)
    }

    /** `/aac` 推流结束之类外部占麦结束后，让兜底采集回来试试 */
    fun resumeFallbackAfterExternalCapture() {
        if (!running) return
        scheduleFallback(FALLBACK_AFTER_XIAOZHI_MS + 200L)
    }

    private fun scheduleFallback(delayMs: Long) {
        val handler = ctrlHandler ?: return
        handler.removeCallbacks(fallbackStartRunnable)
        if (delayMs <= 0) {
            handler.post(fallbackStartRunnable)
        } else {
            handler.postDelayed(fallbackStartRunnable, delayMs)
        }
    }

    private fun scheduleFallbackStop() {
        val handler = ctrlHandler ?: return
        handler.removeCallbacks(fallbackStartRunnable)
        handler.post { stopFallback() }
    }

    private fun stopFallback() {
        ctrlHandler?.removeCallbacks(fallbackStartRunnable)
        synchronized(micLock) {
            val current = fallbackCapture
            fallbackCapture = null
            if (current != null) {
                current.stop()
                log("WoMic：停止兜底采集")
            }
            restoreFallbackAudioModeLocked()
        }
    }

    /**
     * 没有小智采集在跑时才开兜底麦：默认 48kHz 单声道 PCM16，音质到全频带；
     * 叮咚Play 只能 16k；AI 降噪开着且模型就绪时也走 16k（GTCRN 只吃 16k）。
     * 麦克风降噪 / 自动增益 / AI降噪照 WoMic麦克风设置（独立于小智那套配置）；
     * AI 降噪需要先预热插件里的模型，失败时本次按不降噪采集并打日志。
     */
    private fun startFallbackIfNeeded() {
        synchronized(micLock) {
            if (!running || !streaming) return
            if (xiaozhiCaptureCount > 0) return
            if (fallbackCapture != null) return
            val ctx = appContext ?: return
            val now = SystemClock.elapsedRealtime()
            if (now < suppressFallbackUntil) {
                scheduleFallback(suppressFallbackUntil - now)
                return
            }
            // /aac 推流期间麦克风归摄像头网页，等它结束再回来
            if (XiaozhiAssistant.isMicLentForAac()) {
                scheduleFallback(500L)
                return
            }
            val denoise = MeSettings.isWomicMicDenoise(ctx)
            val autoGain = MeSettings.isWomicMicAutoGain(ctx)
            val aiDenoise = if (MeSettings.isWomicMicAiDenoise(ctx)) {
                VoiceWakeBridge.prepareDenoise(ctx).also { ok ->
                    if (!ok) {
                        log("WoMic：AI降噪不可用（${VoiceWakeBridge.errorMessage() ?: "未知原因"}），本次按不降噪采集")
                    }
                }
            } else {
                false
            }
            // 叮咚Play（Intelcht_mrd）麦克风 HAL 只能出 16k，跟 /aac 那边同一个判断；
            // AI 降噪模型也只支持 16k，开了就统一走 16k 采集
            val fallbackRate = if (aiDenoise || Build.MANUFACTURER + Build.MODEL == "Intelcht_mrd") {
                TAP_RATE
            } else {
                FALLBACK_RATE
            }
            enterFallbackAudioModeLocked(ctx, denoise)
            val created = WomicAudioCapture(
                sampleRate = fallbackRate,
                denoise = denoise,
                autoGain = autoGain,
                aiDenoise = aiDenoise,
                onPcm = { samples, length -> onFallbackPcm(samples, length, fallbackRate) },
                onError = { message ->
                    log("WoMic：$message")
                    ctrlHandler?.postDelayed({ onFallbackCaptureError() }, 300L)
                },
                log = { message -> log("WoMic：$message") }
            )
            if (created.start()) {
                fallbackCapture = created
                log(
                    "WoMic：${fallbackRate / 1000}k 兜底麦克风已就绪" +
                            "（WoMic麦克风设置：降噪=$denoise 自动增益=$autoGain AI降噪=$aiDenoise）"
                )
            } else {
                restoreFallbackAudioModeLocked()
            }
        }
    }

    /** WoMic 兜底采集是否正在用 AI 降噪（XiaozhiAssistant 释放降噪模型前要看一眼） */
    fun isFallbackAiDenoiseActive(): Boolean = synchronized(micLock) {
        fallbackCapture?.isAiDenoise == true
    }

    /** 兜底采集运行中意外停止（读失败等）：清掉引用，还需要发就稍后重开 */
    private fun onFallbackCaptureError() {
        var needRetry = false
        synchronized(micLock) {
            val current = fallbackCapture ?: return
            if (!current.isRecording) {
                fallbackCapture = null
                current.stop()
                restoreFallbackAudioModeLocked()
                needRetry = running && streaming && xiaozhiCaptureCount <= 0
                if (needRetry) log("WoMic：兜底采集已停止，稍后重试")
            }
        }
        if (needRetry) scheduleFallback(1000L)
    }

    /**
     * 小智的麦克风降噪开=VOICE_COMMUNICATION 音源，需要通话模式才真正生效。
     * 只在自己是 NORMAL 时切，别人（比如正在通话、小智会话）占着的模式一律不碰。
     */
    @Suppress("DEPRECATION")
    private fun enterFallbackAudioModeLocked(ctx: Context, denoise: Boolean) {
        if (!denoise) return
        if (savedAudioMode != AudioManager.MODE_INVALID) return
        val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (manager.mode != AudioManager.MODE_NORMAL) return
        try {
            savedAudioMode = manager.mode
            savedSpeakerphone = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.isSpeakerphoneOn = true
        } catch (e: Exception) {
            savedAudioMode = AudioManager.MODE_INVALID
            savedSpeakerphone = null
            log("WoMic：切换通话音频模式失败 ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreFallbackAudioModeLocked() {
        val original = savedAudioMode
        if (original == AudioManager.MODE_INVALID) return
        savedAudioMode = AudioManager.MODE_INVALID
        val ctx = appContext ?: return
        val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            savedSpeakerphone?.let { manager.isSpeakerphoneOn = it }
            savedSpeakerphone = null
            manager.mode = original
        } catch (e: Exception) {
            log("WoMic：还原音频模式失败 ${e.message}")
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun closeQuietly(server: ServerSocket?) {
        try {
            server?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun log(message: String) {
        try {
            logSink(message)
        } catch (ignored: Throwable) {
        }
    }
}
