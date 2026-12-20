package com.zyyme.workdayalarmclock.camera

import android.Manifest
import android.R
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Camera
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.Log
import android.util.DisplayMetrics
import android.graphics.Point
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zyyme.workdayalarmclock.ClockActivity
import com.zyyme.workdayalarmclock.DeskActivity
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.PlayerEq
import com.zyyme.workdayalarmclock.camera.MeAmpeWheelCtrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.Charset
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("DEPRECATION")
internal class CameraHttpServer(
    context: Context,
    private val brightness: AmbientBrightnessController,
    private val log: (String) -> Unit,
    private val cameraEnabled: () -> Boolean,
    private val speakerEnabled: () -> Boolean,
    private val framebufferFrame: (ByteArray, Int) -> Unit,
    private val framebufferStreamState: (Boolean) -> Unit,
    /** 麦克风被小智对话占用时返回 true，此时 /aac 不可用 */
    private val micBlocked: () -> Boolean = { false },
    /**
     * `/aac` 要开麦前调用：让常驻的待机语音唤醒把麦克风让出来。
     * 它停 AudioRecord 是异步的，所以调用之后还得重试，不能指望下一次就能开。
     */
    private val onAudioMicNeeded: () -> Unit = {},
    /** `/aac` 的麦克风放掉了（推流结束 / 被会话踢掉 / 开麦失败），该还给待机监听 */
    private val onAudioMicReleased: () -> Unit = {},
    /** 当前均衡器配置，null 视为关闭；电脑音箱每个数据块前轮询热更新 */
    private val eqSettings: () -> PlayerEq.Settings? = { null }
) {
    companion object {
        const val PORT = 8880
        private const val MAX_JPEG_FRAME_BYTES = 16 * 1024 * 1024
        private val HTTP_CHARSET: Charset = Charset.forName("US-ASCII")
        private val HTML_CHARSET: Charset = Charset.forName("UTF-8")

        /** 最后一路客户端断开后相机继续保持的时长，OBS自动重连默认10秒，这里给到15秒 */
        private const val CAMERA_WARM_KEEP_MS = 15_000L

        /** /aac 开麦克风的最多尝试次数：待机监听让麦 + AudioRecord 异步 release，基本要等一轮 */
        private const val AUDIO_START_ATTEMPTS = 3

        /** 每次重试之间等多久 */
        private const val AUDIO_START_RETRY_MS = 200L
    }

    private val appContext = context.applicationContext
    private val meBgCamCtrl = MeBgCamCtrl(appContext)
    private val meAmpeWheelCtrl = MeAmpeWheelCtrl(appContext)
    private val running = AtomicBoolean(false)
    private val stateLock = Any()
    private val sessionChangeLock = Any()
    private val audioSessionChangeLock = Any()
    private val streamLockState = Any()
    private val clients = LinkedHashMap<Socket, CameraStreamPipeline>()
    private val audioClients = LinkedHashSet<Socket>()
    private val framebufferSessionLock = Any()
    @Volatile private var password = ""
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var activeFramebufferSocket: Socket? = null
    private var activePipeline: CameraStreamPipeline? = null
    // 独立线程：保持到期后的 stop() 可能要几百毫秒，不能放主线程。
    private var releaseThread: HandlerThread? = null
    @Volatile private var releaseHandler: Handler? = null
    @Volatile private var pendingPipelineRelease: Runnable? = null
    private var activeAudioPipeline: AacAudioPipeline? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var streamLockUsers = 0
    private var highPerfWifiLock: WifiManager.WifiLock? = null
    private var highPerfLockUsers = 0

    init {
        FramebufferVideoRenderer.initialize(appContext)
    }

    fun handleSensorKeyEvent(keyCode: Int, isDown: Boolean): Boolean =
        meBgCamCtrl.handleSensorKeyEvent(keyCode, isDown)

    fun start(cameraPassword: String): Boolean {
        val cleanPassword = normalizePassword(cameraPassword)
        if (running.get()) {
            updatePassword(cleanPassword)
            return true
        }
        password = cleanPassword
        if (!running.compareAndSet(false, true)) return true

        return try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
            serverSocket = socket
            acceptThread = Thread({ acceptLoop(socket) }, "camera-http-accept").apply { start() }
            meAmpeWheelCtrl.onServerStart()
            log("摄像头HTTP服务已启动，端口$PORT")
            true
        } catch (e: Exception) {
            running.set(false)
            serverSocket = null
            log("摄像头HTTP服务启动失败：${e.message}")
            false
        }
    }

    fun updatePassword(cameraPassword: String) {
        val cleanPassword = normalizePassword(cameraPassword)
        if (password == cleanPassword) return
        password = cleanPassword
        closeActiveSession()
        closeActiveAudioSession()
        log("摄像头密码已更新，现有媒体流已断开")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        meAmpeWheelCtrl.shutdown()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        synchronized(framebufferSessionLock) {
            val socket = activeFramebufferSocket
            activeFramebufferSocket = null
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            if (socket != null) framebufferStreamState(false)
        }
        FramebufferVideoRenderer.stop()
        cancelPendingPipelineRelease()
        closeActiveSession()
        closeActiveAudioSession()
        acceptThread?.interrupt()
        acceptThread = null
        releaseThread?.quit()
        releaseThread = null
        releaseHandler = null
        log("摄像头HTTP服务已停止")
    }

    private fun normalizePassword(value: String): String {
        return value.trim().trim('/')
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (running.get()) {
            try {
                val socket = listener.accept().apply {
                    tcpNoDelay = true
                    soTimeout = 5_000
                }
                Thread({ handleClient(socket) }, "camera-http-client").start()
            } catch (e: SocketException) {
                if (running.get()) log("摄像头HTTP监听失败：${e.message}")
            } catch (e: Exception) {
                if (running.get()) log("摄像头HTTP连接失败：${e.message}")
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var pipeline: CameraStreamPipeline? = null
        var audioPipeline: AacAudioPipeline? = null
        try {
            val request = readRequest(socket) ?: return
            val path = request.path
            if ((request.method == "POST" || request.method == "PUT") && path == "/aplay") {
                if (!speakerEnabled()) {
                    writeEmptyResponse(socket, 404, "Not Found")
                    return
                }
                if (request.expectContinue) {
                    socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(HTTP_CHARSET))
                    socket.getOutputStream().flush()
                }
                socket.soTimeout = 0
                streamPcm(socket, request)
                return
            }
            if (path == "/fbinfo") {
                if (request.method == "GET") {
                    writeFramebufferInfo(socket)
                } else {
                    writeEmptyResponse(socket, 405, "Method Not Allowed")
                }
                return
            }
            if (path == "/fb264" || path == "/fb265") {
                if (request.method != "POST" && request.method != "PUT") {
                    writeEmptyResponse(socket, 405, "Method Not Allowed")
                    return
                }
                streamFramebufferVideo(socket, request, path == "/fb265")
                return
            }
            if (path == "/fb") {
                if (request.method != "POST" && request.method != "PUT") {
                    writeEmptyResponse(socket, 405, "Method Not Allowed")
                    return
                }
                streamFramebuffer(socket, request)
                return
            }
            if (path?.let { meBgCamCtrl.matches(it) } == true) {
                meBgCamCtrl.handle(socket, request.method, request.uri)
                return
            }
            if (path?.let { meAmpeWheelCtrl.matches(it) } == true) {
                meAmpeWheelCtrl.handle(socket, request.method, request.uri)
                return
            }
            if (path?.let { "/sysinfo" == it } == true) {
                writeSysInfo(socket)
                return
            }
            // 上面是无验证的，下面是有验证的
            if (!cameraEnabled()) {
                writeEmptyResponse(socket, 404, "Not Found")
                return
            }
            if (path == "/" && request.method == "GET") {
                writePlayerPage(socket)
                return
            }
            if (path?.let { isAvcCapabilityRoute(it) } == true) {
                writeAvcCapability(socket)
                return
            }
            if (path?.let { isCameraInfoRoute(it) } == true) {
                writeCameraInfo(socket, request.uri)
                return
            }
            if (path?.let { isBrightnessRoute(it) } == true) {
                writeBrightness(socket)
                return
            }
            if (path?.let { isAacRoute(it) } == true) {
                if (!canStreamMicrophone()) {
                    writeEmptyResponse(socket, 204, "No Content")
                    return
                }
                if (micBlocked()) {
                    log("麦克风正在给小智对话使用，/aac 暂时不可用")
                    writeEmptyResponse(socket, 409, "Conflict")
                    return
                }
                // ag：带参数就开自动增益（网页上的「自动增益」勾选框，值是什么都行）
                val autoGain = request.uri.getQueryParameters("ag").isNotEmpty()
                audioPipeline = acquireAudioPipeline(socket, autoGain)
                if (audioPipeline == null) {
                    writeEmptyResponse(socket, 503, "Service Unavailable")
                    return
                }
                socket.soTimeout = 0
                streamAac(socket, audioPipeline)
                return
            }
            var route = path?.let { parseRoute(it) }
            if (route == null || !cameraExists(route)) {
                writeEmptyResponse(socket, 404, "Not Found")
                return
            }

            if (route.format == CameraStreamFormat.AVC) {
                val bitrateValues = request.uri.getQueryParameters("b")
                if (bitrateValues.isNotEmpty()) {
                    val kbps = bitrateValues.singleOrNull()?.let { parseOneBasedIndex(it) }
                    if (kbps == null || kbps > Int.MAX_VALUE / 1000) {
                        writeEmptyResponse(socket, 400, "Bad Request")
                        return
                    }
                    route = route.copy(bitrateBps = kbps * 1000)
                }
            }

            pipeline = acquirePipeline(route, socket)
            if (pipeline == null) {
                writeEmptyResponse(socket, 503, "Service Unavailable")
                return
            }
            socket.soTimeout = 0
            when (route.format) {
                CameraStreamFormat.MJPEG -> streamMjpeg(socket, pipeline)
                CameraStreamFormat.AVC -> {
                    val config = pipeline.awaitAvcConfig(10_000L)
                    if (config == null) {
                        writeEmptyResponse(socket, 503, "Service Unavailable")
                    } else {
                        streamAvc(socket, pipeline, config)
                    }
                }
            }
        } catch (e: Exception) {
            print2LogView("HTTP客户端处理失败：${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
        } finally {
            releaseClient(socket, pipeline)
            releaseAudioClient(socket, audioPipeline)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val uri: Uri,
        val body: InputStream,
        val expectContinue: Boolean,
        val contentType: String?
    )

    private fun readRequest(socket: Socket): HttpRequest? {
        val input = socket.getInputStream()
        val requestLine = readHttpLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size != 3 || parts[0] !in setOf("GET", "POST", "PUT")) return null

        var headerCount = 0
        var chunked = false
        var expectContinue = false
        var contentType: String? = null
        while (true) {
            val line = readHttpLine(input) ?: return null
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > 100) return null
            if (line.substringBefore(':').trim().equals("Transfer-Encoding", ignoreCase = true)) {
                chunked = line.substringAfter(':').trim().split(',')
                    .any { it.trim().equals("chunked", ignoreCase = true) }
            }
            if (line.substringBefore(':').trim().equals("Expect", ignoreCase = true)) {
                expectContinue = line.substringAfter(':').trim()
                    .equals("100-continue", ignoreCase = true)
            }
            if (line.substringBefore(':').trim().equals("Content-Type", ignoreCase = true)) {
                contentType = line.substringAfter(':').trim()
            }
        }

        val uri = try {
            Uri.parse(parts[1])
        } catch (_: Exception) {
            return null
        }
        if (uri.fragment != null) return null
        val body = if (chunked) ChunkedInputStream(input) else input
        return HttpRequest(parts[0], uri.path.toString(), uri, body, expectContinue, contentType)
    }

    private fun writeFramebufferInfo(socket: Socket) {
        val metrics = DisplayMetrics()
        var width = MeService.me?.fbinfoX ?: 0
        var height = MeService.me?.fbinfoY ?: 0
        if (MeService.me == null || MeService.me!!.fbinfoX == 0 || MeService.me!!.fbinfoY == 0) {
            // 在正常情况下永远不可能走到这里
            val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.defaultDisplay.getMetrics(metrics)
            width = metrics.widthPixels
            height = metrics.heightPixels
        }
        val stride = width.toLong() * 4L
        val frameSize = stride * height
        val body = JSONObject()
            .put("device", "Android display")
            .put("width", width)
            .put("height", height)
            .put("width_virtual", width)
            .put("height_virtual", height)
            .put("bits_per_pixel", 32)
            .put("format", "xrgb8888")
            .put("stride", stride)
            .put("frame_size", frameSize)
            .put("memory_size", frameSize.coerceAtMost(0xffffffffL))
            .put("y_pan_step", 0)
            .put("double_buffer", false)
            .put("red_offset", 16)
            .put("red_length", 8)
            .put("green_offset", 8)
            .put("green_length", 8)
            .put("blue_offset", 0)
            .put("blue_length", 8)
            .put("alpha_offset", 0)
            .put("alpha_length", 0)
            .toString()
            .toByteArray(HTML_CHARSET)
        writeJsonResponse(socket, 200, "OK", body)
    }

    private fun streamFramebuffer(socket: Socket, request: HttpRequest) {
        val boundary = parseMultipartBoundary(request.contentType)
        if (boundary == null) {
            writeJsonResponse(
                socket,
                400,
                "Bad Request",
                """{"error":"Content-Type must be multipart/x-mixed-replace with a boundary"}"""
                    .toByteArray(HTML_CHARSET)
            )
            return
        }
        acquireHighPerfWifiLock()
        var frameCount = 0L
        var jpegBytes = 0L
        try {
            synchronized(framebufferSessionLock) {
                if (!running.get()) return
                val previous = activeFramebufferSocket
                activeFramebufferSocket = socket
                if (previous != null) {
                    try {
                        previous.close()
                    } catch (_: Exception) {
                    }
                    framebufferStreamState(false)
                }
                FramebufferVideoRenderer.stop()
                framebufferStreamState(true)
            }
            if (request.expectContinue) {
                socket.getOutputStream().write(
                    "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(HTTP_CHARSET)
                )
                socket.getOutputStream().flush()
            }
            socket.soTimeout = 0
            val boundaryLine = "--$boundary"
            while (running.get() && !socket.isClosed && activeFramebufferSocket === socket) {
                val line = readHttpLine(request.body)
                    ?: throw EOFException("missing MJPEG boundary")
                if (line == "$boundaryLine--") break
                if (line != boundaryLine) {
                    throw IllegalArgumentException("invalid MJPEG boundary")
                }

                var contentLength: Int? = null
                var partContentType: String? = null
                var headerCount = 0
                while (true) {
                    val header = readHttpLine(request.body)
                        ?: throw EOFException("truncated MJPEG part headers")
                    if (header.isEmpty()) break
                    headerCount++
                    if (headerCount > 32) {
                        throw IllegalArgumentException("too many MJPEG part headers")
                    }
                    val name = header.substringBefore(':').trim()
                    val value = header.substringAfter(':', "").trim()
                    when {
                        name.equals("Content-Length", ignoreCase = true) ->
                            contentLength = value.toIntOrNull()
                        name.equals("Content-Type", ignoreCase = true) ->
                            partContentType = value
                    }
                }
                if (partContentType != null &&
                    !partContentType.startsWith("image/jpeg", ignoreCase = true)
                ) {
                    throw IllegalArgumentException("MJPEG part is not image/jpeg")
                }
                val frameLength = contentLength
                    ?: throw IllegalArgumentException("MJPEG part is missing Content-Length")
                if (frameLength <= 0 || frameLength > MAX_JPEG_FRAME_BYTES) {
                    throw IllegalArgumentException("invalid JPEG frame size: $frameLength")
                }

                val jpeg = FramebufferJpegBufferPool.acquire(frameLength)
                var frame: ByteArray? = jpeg
                try {
                    var offset = 0
                    while (offset < frameLength) {
                        val count = request.body.read(jpeg, offset, frameLength - offset)
                        if (count < 0) throw EOFException("truncated JPEG frame")
                        if (count == 0) continue
                        offset += count
                    }
                    if (readHttpLine(request.body) != "") {
                        throw IllegalArgumentException("missing MJPEG part terminator")
                    }
                    synchronized(framebufferSessionLock) {
                        // A replaced reader may still have a complete frame buffered locally.
                        if (activeFramebufferSocket !== socket) return
                        framebufferFrame(jpeg, frameLength)
                        frame = null
                    }
                } finally {
                    frame?.let(FramebufferJpegBufferPool::release)
                }
                frameCount++
                jpegBytes += frameLength
            }
            if (frameCount == 0L) {
                throw IllegalArgumentException("empty MJPEG stream")
            }
            val response = """{"ok":true,"frames":$frameCount,"jpeg_bytes":$jpegBytes}"""
                .toByteArray(HTML_CHARSET)
            writeJsonResponse(socket, 200, "OK", response)
            log("桌面画面串流已结束：$frameCount 帧，$jpegBytes 字节")
        } catch (e: Exception) {
            val status = if (frameCount == 0L) 400 else 502
            val reason = if (status == 400) "Bad Request" else "Bad Gateway"
            log("桌面画面串流失败：${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
            val response = """{"error":"MJPEG stream failed","frames":$frameCount,"jpeg_bytes":$jpegBytes}"""
                .toByteArray(HTML_CHARSET)
            writeJsonResponse(socket, status, reason, response)
        } finally {
            releaseHighPerfWifiLock()
            synchronized(framebufferSessionLock) {
                // The old reader must not clear the replacement session's renderer state.
                if (activeFramebufferSocket === socket) {
                    activeFramebufferSocket = null
                    framebufferStreamState(false)
                }
            }
        }
    }

    private fun streamFramebufferVideo(socket: Socket, request: HttpRequest, hevc: Boolean) {
        val codec = if (hevc) FramebufferVideoCodec.HEVC else FramebufferVideoCodec.AVC
        val codecName = if (hevc) "H.265" else "H.264"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            FramebufferVideoRenderer.notifyUnsupported(codec)
            writeEmptyResponse(socket, 501, "Not Implemented")
            return
        }
        if (!FramebufferVideoRenderer.canDecode(codec)) {
            FramebufferVideoRenderer.notifyUnsupported(codec)
            writeEmptyResponse(socket, 415, "Unsupported Media Type")
            return
        }

        acquireHighPerfWifiLock()
        var streamStateStarted = false
        var totalBytes = 0L
        try {
            synchronized(framebufferSessionLock) {
                if (!running.get()) return
                val previous = activeFramebufferSocket
                activeFramebufferSocket = socket
                try {
                    previous?.close()
                } catch (_: Exception) {
                }
            }
            if (!FramebufferVideoRenderer.start(codec)) {
                FramebufferVideoRenderer.notifyUnsupported(codec)
                writeEmptyResponse(socket, 415, "Unsupported Media Type")
                return
            }
            framebufferStreamState(true)
            streamStateStarted = true
            if (request.expectContinue) {
                socket.getOutputStream().write(
                    "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(HTTP_CHARSET)
                )
                socket.getOutputStream().flush()
            }
            socket.soTimeout = 5_000
            val buffer = ByteArray(64 * 1024)
            while (running.get() && !socket.isClosed && activeFramebufferSocket === socket) {
                if (FramebufferVideoRenderer.isFailed()) {
                    throw IllegalStateException("$codecName 解码器已停止")
                }
                val count = try {
                    request.body.read(buffer)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                if (count < 0) break
                if (count == 0) continue
                FramebufferVideoRenderer.feed(buffer, count)
                totalBytes += count
            }
            if (totalBytes == 0L) throw IllegalArgumentException("empty video stream")
            val response = """{"ok":true,"codec":"$codecName","bytes":$totalBytes}"""
                .toByteArray(HTML_CHARSET)
            writeJsonResponse(socket, 200, "OK", response)
            log("$codecName 视频串流已结束：$totalBytes 字节")
        } catch (e: Exception) {
            val status = if (totalBytes == 0L) 400 else 502
            val reason = if (status == 400) "Bad Request" else "Bad Gateway"
            log("$codecName 视频串流失败：${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
            val response = """{"error":"$codecName stream failed","bytes":$totalBytes}"""
                .toByteArray(HTML_CHARSET)
            try {
                writeJsonResponse(socket, status, reason, response)
            } catch (_: Exception) {
            }
        } finally {
            releaseHighPerfWifiLock()
            var ownsSession = false
            synchronized(framebufferSessionLock) {
                if (activeFramebufferSocket === socket) {
                    activeFramebufferSocket = null
                    ownsSession = true
                }
            }
            if (ownsSession) {
                FramebufferVideoRenderer.stop()
                if (streamStateStarted) framebufferStreamState(false)
            }
        }
    }

    private fun parseMultipartBoundary(contentType: String?): String? {
        if (contentType == null) return null
        val parameters = contentType.split(';')
        val mediaType = parameters.firstOrNull()?.trim()
        if (!mediaType.equals("multipart/x-mixed-replace", ignoreCase = true) &&
            !mediaType.equals("multipart/mixed", ignoreCase = true)
        ) {
            return null
        }
        val boundary = parameters.drop(1).firstNotNullOfOrNull { parameter ->
            if (parameter.substringBefore('=').trim().equals("boundary", ignoreCase = true)) {
                parameter.substringAfter('=', "").trim().removeSurrounding("\"")
            } else {
                null
            }
        }
        return boundary?.takeIf {
            it.isNotEmpty() && it.length <= 200 && '\r' !in it && '\n' !in it
        }
    }

    private fun writeJsonResponse(socket: Socket, status: Int, reason: String, body: ByteArray) {
        val header = "HTTP/1.0 $status $reason\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(header.toByteArray(HTTP_CHARSET))
        output.write(body)
        output.flush()
    }

    private class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private var remaining = 0
        private var finished = false

        override fun read(): Int {
            if (!ensureChunk()) return -1
            val value = input.read()
            if (value < 0) throw EOFException("truncated chunk")
            remaining--
            if (remaining == 0) consumeCrlf()
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!ensureChunk()) return -1
            val count = input.read(buffer, offset, minOf(length, remaining))
            if (count < 0) throw EOFException("truncated chunk")
            if (count == 0) return 0
            remaining -= count
            if (remaining == 0) consumeCrlf()
            return count
        }

        // 让上层能估算内核里还压着多少没读的音频(跳读要用)
        override fun available(): Int = remaining + input.available()

        private fun ensureChunk(): Boolean {
            if (finished) return false
            if (remaining > 0) return true
            val line = readLine() ?: throw EOFException("missing chunk header")
            val sizeText = line.substringBefore(';').trim()
            remaining = sizeText.toIntOrNull(16)
                ?: throw IllegalArgumentException("invalid chunk size: $line")
            if (remaining == 0) {
                while (true) {
                    val trailer = readLine() ?: throw EOFException("missing chunk trailer")
                    if (trailer.isEmpty()) break
                }
                finished = true
                return false
            }
            return true
        }

        private fun consumeCrlf() {
            if (input.read() != '\r'.code || input.read() != '\n'.code) {
                throw IllegalArgumentException("invalid chunk terminator")
            }
        }

        private fun readLine(): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) return null
                if (value == '\n'.code) return bytes.toString(HTTP_CHARSET.name()).trimEnd('\r')
                if (bytes.size() >= 8192) throw IllegalArgumentException("chunk line too long")
                bytes.write(value)
            }
        }
    }

    private fun readHttpLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else bytes.toString(HTTP_CHARSET.name())
            if (value == '\n'.code) return bytes.toString(HTTP_CHARSET.name()).trimEnd('\r')
            if (bytes.size() >= 8192) return null
            bytes.write(value)
        }
    }

    private fun parseRoute(path: String): CameraStreamKey? {
        val prefix = if (password.isEmpty()) "" else "/$password"

        val avcPrefix = "$prefix/avc/"
        if (path.startsWith(avcPrefix)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
            val indices = parseCameraIndices(path.substring(avcPrefix.length)) ?: return null
            return CameraStreamKey(CameraStreamFormat.AVC, indices.first, indices.second)
        }

        val mjpegPrefix = "$prefix/"
        if (!path.startsWith(mjpegPrefix)) return null
        val indices = parseCameraIndices(path.substring(mjpegPrefix.length)) ?: return null
        return CameraStreamKey(CameraStreamFormat.MJPEG, indices.first, indices.second)
    }

    private fun isAvcCapabilityRoute(path: String): Boolean {
        val prefix = if (password.isEmpty()) "" else "/$password"
        return path == "$prefix/avc/capability"
    }

    private fun isCameraInfoRoute(path: String): Boolean {
        val prefix = if (password.isEmpty()) "" else "/$password"
        return path == "$prefix/caminfo"
    }

    private fun isBrightnessRoute(path: String): Boolean {
        val prefix = if (password.isEmpty()) "" else "/$password"
        return path == "$prefix/brightness"
    }

    private fun isAacRoute(path: String): Boolean {
        val prefix = if (password.isEmpty()) "" else "/$password"
        return path == "$prefix/aac"
    }

    private fun print2LogView(s: String) {
        MeService.me?.print2LogView("CameraHttp: $s")
    }

    private fun releasePcmTrack(track: AudioTrack?) {
        if (track == null) return

        // AudioTrack 初始化失败时 state == STATE_UNINITIALIZED，
        // 此时不能调用 stop()/flush()，否则会抛：
        // "stop() called on uninitialized AudioTrack"。
        if (track.state == AudioTrack.STATE_INITIALIZED) {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                // 丢掉尚未播放的数据，断开连接时不要留下播放尾巴。
                track.flush()
            } catch (_: Exception) {
            }
        }

        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    /** little-endian 16bit PCM 字节转 short，count 为字节数（偶数） */
    private fun pcmBytesToShorts(src: ByteArray, count: Int, dst: ShortArray) {
        var i = 0
        var j = 0
        while (i < count) {
            dst[j++] = ((src[i].toInt() and 0xFF) or (src[i + 1].toInt() shl 8)).toShort()
            i += 2
        }
    }

    private fun pcmShortsToBytes(src: ShortArray, count: Int, dst: ByteArray) {
        var i = 0
        var j = 0
        while (i < count) {
            val v = src[j++].toInt()
            dst[i] = v.toByte()
            dst[i + 1] = (v shr 8).toByte()
            i += 2
        }
    }

    private fun streamPcm(socket: Socket, request: HttpRequest) {
        var track: AudioTrack? = null
        acquireHighPerfWifiLock()
        try {
            val rate = request.uri.getQueryParameter("rate")?.toIntOrNull() ?: 44100
            val channels = request.uri.getQueryParameter("channels")?.toIntOrNull() ?: 2
            if (rate !in 8000..192000 || channels !in 1..2) {
                print2LogView("电脑音箱参数不支持：rate=$rate channels=$channels")
                writeEmptyResponse(socket, 400, "Unsupported")
                return
            }
            var appliedEq = eqSettings() ?: PlayerEq.Settings.OFF
            val eq = PlayerEq(appliedEq)
            eq.setSampleRate(rate.toDouble())
            var eqActive = appliedEq.active

            val channelMask = if (channels == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            var frameBytes = rate * channels * 2 / 1000  // 每 ms 的字节数
            val minBufferFallback = AudioTrack.getMinBufferSize(
                rate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            // 与 aplay 保持一致：40ms 缓冲，低延迟，靠饿读追赶而不是靠大缓冲兜底
            val minBuffer = (frameBytes * 40).coerceAtLeast(minBufferFallback)
            if (minBuffer <= 0) {
                print2LogView("电脑音箱无法获取缓冲区：rate=$rate channels=$channels result=$minBuffer")
                writeEmptyResponse(socket, 415, "Unsupported Media Type")
                return
            } else {
                // frameBytes 是每毫秒的字节数，minBuffer/frameBytes 已经是毫秒了
                print2LogView("电脑音箱连接 缓冲：${minBuffer}B (约${minBuffer / frameBytes}ms)")
            }

            track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuffer)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                val legacyTrack = try {
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        rate,
                        channelMask,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuffer,
                        AudioTrack.MODE_STREAM
                    )
                } catch (e: IllegalArgumentException) {
                    print2LogView("小缓冲区不可用：$minBuffer，回退到 $minBufferFallback：${e.message}")
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        rate,
                        channelMask,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBufferFallback,
                        AudioTrack.MODE_STREAM
                    )
                }
                legacyTrack
            }

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                print2LogView("电脑音箱初始化失败：rate=$rate channels=$channels state=${track.state}")
                releasePcmTrack(track)
                track = null
                writeEmptyResponse(socket, 415, "Unsupported Media Type")
                return
            }
            socket.getOutputStream().write(
                "HTTP/1.0 200 OK\r\nConnection: close\r\n\r\n".toByteArray(HTTP_CHARSET)
            )
            socket.getOutputStream().flush()
            track.play()
            frameBytes = channels * 2
            // 15ms 一块：进程内排队小，跳读的控制粒度也够
            val buffer = ByteArray(
                (rate.toLong() * frameBytes * 15 / 1000).toInt().coerceAtLeast(1024) + frameBytes
            )
            val eqSamples = ShortArray(buffer.size / 2)
            // 目标是 AudioTrack 自己的缓冲 + 25ms 余量。下位机 CPU 一忙，旧音频
            // 会攒在 socket 和 AudioTrack 缓冲里(上位机估算不了)，一旦攒下就会
            // 一直背着；超过目标就从流里直接跳读丢掉，延迟立刻回落。
            val sinkFrames = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track.bufferSizeInFrames
            } else {
                minBuffer / frameBytes
            }).coerceAtLeast(1).toLong()
            val bytesPerMs = rate.toLong() * frameBytes / 1000
            // 用 AudioTrack 实际给的缓冲当排队基准：请求 40ms 时设备常常给回
            // 70-90ms，写死会让目标低于真实地板，跳读永远在触发。
            val sinkLimitBytes: Long = sinkFrames * frameBytes
            val deadbandBytes = bytesPerMs * 12
            val maxSkipBytes = bytesPerMs * 250
            val skipBuf = ByteArray(8 * 1024)
            var pending = 0
            var readBytes = 0L
            var skippedBytes = 0L
            var playedFrames = 0L
            var lastHead = 0
            var lastLog = 0L
            while (true) {
                // 均衡器配置热更新，处理只在本线程做
                val latestEq = eqSettings() ?: PlayerEq.Settings.OFF
                if (latestEq != appliedEq) {
                    appliedEq = latestEq
                    eq.applySettings(latestEq)
                    eqActive = latestEq.active
                    print2LogView(if (eqActive) "电脑音箱均衡器已启用" else "电脑音箱均衡器已关闭")
                }
                // 先量后排、再读：只有还没进 AudioTrack 的旧音频才丢得掉
                val head = track.playbackHeadPosition
                val delta = (head - lastHead).toLong() and 0xFFFFFFFFL
                // 每轮最多前进 1 秒；异常的跳变(track 被复位)直接忽略，免得计数崩掉
                if (delta <= rate) {
                    playedFrames += delta
                }
                lastHead = head
                val available = try {
                    request.body.available().toLong()
                } catch (_: Exception) {
                    0L
                }
                // 播放头在欠载时会停住，这里推算出来的积压会大于缓冲本身，必须夹住
                val sinkNow = (readBytes - playedFrames * frameBytes - skippedBytes)
                    .coerceIn(0L, sinkLimitBytes)
                // 声卡里那部分丢不掉，不参与判断：目标 = 当前积压 + 余量。
                // 用缓冲上限当目标会白留一大截在 socket 里，越同步越慢。
                val targetBytes = sinkNow + bytesPerMs * 25
                var excess = sinkNow + available - targetBytes
                if (excess >= deadbandBytes) {
                    if (excess > maxSkipBytes) excess = maxSkipBytes
                    excess -= excess % frameBytes
                    var dropped = 0L
                    while (dropped < excess) {
                        val want = minOf(excess - dropped, skipBuf.size.toLong()).toInt()
                        val n = request.body.read(skipBuf, 0, want)
                        if (n <= 0) break
                        readBytes += n
                        skippedBytes += n
                        dropped += n
                    }
                    val now = System.currentTimeMillis()
                    if (dropped > 0 && now - lastLog >= 10000) {
                        lastLog = now
                        print2LogView(
                            "电脑音箱: 排队 ${sinkNow / bytesPerMs}ms " +
                                "目标 ${targetBytes / bytesPerMs}ms，" +
                                "跳读 ${dropped / bytesPerMs}ms(累计 ${skippedBytes / bytesPerMs}ms)"
                        )
                    }
                }
                val readStart = System.nanoTime()
                val count = request.body.read(buffer, pending, buffer.size - pending)
                if (count < 0) break
                if (count == 0) continue
                readBytes += count
                var total = pending + count
                // 读之前声卡还剩多少没播(字节)，用来区分"正常等包"和"真的断粮"。
                // 只处理"明显卡住"这种网络事故：平时上位机每 10-60ms 送一批，
                // 缓冲薄的时候正常等包也会卡 40-60ms，这期间声卡一直在放，不该丢；
                // 超过正常间隔一个身位才动手。只丢这一轮已经读到的字节，绝不额外读
                // ——额外读会阻塞，阻塞多久声卡就饿多久，那就是一次卡顿。
                val gapMs = (System.nanoTime() - readStart) / 1_000_000
                if (gapMs > 80) {
                    var drop = minOf(bytesPerMs * (gapMs - 20), maxSkipBytes)
                        .coerceAtLeast(0L)
                    if (drop > total) drop = total.toLong()
                    drop -= drop % frameBytes // 帧对齐，别把采样劈开
                    if (drop > 0) {
                        // pending 里那点尾巴还在前面，一起往后挪
                        System.arraycopy(
                            buffer, drop.toInt(), buffer, 0, (total - drop).toInt()
                        )
                        total -= drop.toInt()
                        skippedBytes += drop
                        val now = System.currentTimeMillis()
                        if (now - lastLog >= 10000) {
                            lastLog = now
                            print2LogView(
                                "电脑音箱: 饿读追赶 卡了 ${gapMs}ms，" +
                                    "丢 ${drop / bytesPerMs}ms(累计 ${skippedBytes / bytesPerMs}ms)"
                            )
                        }
                    }
                }
                val writable = total - (total % frameBytes)
                if (eqActive) {
                    pcmBytesToShorts(buffer, writable, eqSamples)
                    eq.process(eqSamples, writable / frameBytes, channels)
                    pcmShortsToBytes(eqSamples, writable, buffer)
                }
                var offset = 0
                while (offset < writable) {
                    val length = writable - offset
                    val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        track.write(buffer, offset, length, AudioTrack.WRITE_BLOCKING)
                    } else {
                        @Suppress("DEPRECATION")
                        track.write(buffer, offset, length)
                    }
                    if (written < 0) {
                        throw IllegalStateException("AudioTrack.write failed: $written")
                    }
                    if (written == 0) {
                        Thread.sleep(1L)
                    } else {
                        offset += written
                    }
                }
                pending = total - writable
                if (pending > 0) {
                    System.arraycopy(buffer, writable, buffer, 0, pending)
                }
            }
        } catch (e: Exception) {
            print2LogView("电脑音箱播放失败：${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
            throw e
        } finally {
            releaseHighPerfWifiLock()
            // 每个 Socket 都只回收自己的 AudioTrack。
            // 因此多个设备可以同时播放；旧连接即使晚于新连接退出，
            // 也只会释放旧连接自己的 Track，不会碰新连接。
            releasePcmTrack(track)
            track = null
        }
    }

    private fun canStreamMicrophone(): Boolean {
        if (!AacAudioPipeline.isPlatformSupported()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun writeBrightness(socket: Socket) {
        val body = brightness.level.toString().toByteArray(HTTP_CHARSET)
        val header = "HTTP/1.0 200 OK\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Content-Type: text/plain; charset=us-ascii\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(header.toByteArray(HTTP_CHARSET))
        output.write(body)
        output.flush()
    }

    /** 设备状态：和小智 MCP 的 self.get_device_status 是同一份 json */
    private fun writeSysInfo(socket: Socket) {
        val json = MeService.me?.deviceStatusJson().orEmpty()
        val body = (if (json.isEmpty()) "{}" else json).toByteArray(HTML_CHARSET)
        val header = "HTTP/1.0 200 OK\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(header.toByteArray(HTTP_CHARSET))
        output.write(body)
        output.flush()
    }

    private fun writeAvcCapability(socket: Socket) {
        val supported = isAvcEncoderUsable()
        val body = "{\"supported\":$supported}"
            .toByteArray(HTTP_CHARSET)
        val header = "HTTP/1.0 200 OK\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(header.toByteArray(HTTP_CHARSET))
        output.write(body)
        output.flush()
    }

    private fun writeCameraInfo(socket: Socket, uri: Uri) {
        val text = uri.getQueryParameter("camera")
        val camera = if (text.isNullOrEmpty()) 1 else parseOneBasedIndex(text)
        if (camera == null) {
            writeEmptyResponse(socket, 400, "Bad Request")
            return
        }
        val index = camera - 1
        val mjpegLevels = if (cameraExists(CameraStreamKey(CameraStreamFormat.MJPEG, index))) {
            MjpegCameraPipeline.supportedResolutions(index)
        } else {
            emptyList()
        }
        val avc = if (cameraExists(CameraStreamKey(CameraStreamFormat.AVC, index))) {
            AvcCameraPipeline.probeAvc(appContext, index)
        } else {
            Pair(false, emptyList())
        }
        val body = JSONObject()
            .put("camera", camera)
            .put("cameras", cameraCount())
            .put("avcSupported", avc.first)
            .put("avc", levelsJson(avc.second))
            .put("mjpeg", levelsJson(mjpegLevels))
            .toString()
            .toByteArray(Charsets.UTF_8)
        writeJsonResponse(socket, 200, "OK", body)
    }

    /** 摄像头总数：AVC 侧含逻辑相机背后的物理镜头（getPhysicalCameraIds），比 Camera1 的 2 个更全。 */
    private fun cameraCount(): Int {
        val avcCount = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) 0
        else AvcCameraPipeline.cameraCount(appContext)
        val mjpegCount = try {
            Camera.getNumberOfCameras()
        } catch (_: Exception) {
            0
        }
        return maxOf(avcCount, mjpegCount)
    }

    private fun levelsJson(levels: List<Pair<Int, Int>>): JSONArray {
        val array = JSONArray()
        levels.forEachIndexed { position, size ->
            array.put(
                JSONObject()
                    .put("level", position + 1)
                    .put("width", size.first)
                    .put("height", size.second)
            )
        }
        return array
    }

    private fun isAvcEncoderUsable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false

        var encoder: MediaCodec? = null
        var inputSurface: Surface? = null
        var started = false
        return try {
            val testEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = testEncoder
            val capabilities = testEncoder.codecInfo.getCapabilitiesForType(
                MediaFormat.MIMETYPE_VIDEO_AVC
            )
            if (!capabilities.colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
            ) return false
            val videoCapabilities = capabilities.videoCapabilities ?: return false
            val testSize = listOf(
                Pair(640, 480),
                Pair(1280, 720),
                Pair(320, 240),
                Pair(1920, 1080),
                Pair(176, 144)
            ).firstOrNull { (width, height) ->
                try {
                    videoCapabilities.areSizeAndRateSupported(width, height, 15.0)
                } catch (_: Exception) {
                    false
                }
            } ?: return false
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                testSize.first,
                testSize.second
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 512_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            testEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = testEncoder.createInputSurface()
            testEncoder.start()
            started = true
            true
        } catch (_: Exception) {
            false
        } finally {
            if (started) {
                try {
                    encoder?.stop()
                } catch (_: Exception) {
                }
            }
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseCameraIndices(value: String): Pair<Int, Int?>? {
        val parts = value.split('/')
        if (parts.size !in 1..2) return null
        val cameraIndex = parseOneBasedIndex(parts[0]) ?: return null
        val resolutionIndex = if (parts.size == 2) {
            parseOneBasedIndex(parts[1]) ?: return null
        } else {
            null
        }
        return Pair(cameraIndex - 1, resolutionIndex?.minus(1))
    }

    private fun parseOneBasedIndex(value: String): Int? {
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        val index = value.toIntOrNull() ?: return null
        return if (index > 0) index else null
    }

    private fun cameraExists(key: CameraStreamKey): Boolean {
        val count = try {
            when (key.format) {
                CameraStreamFormat.MJPEG -> Camera.getNumberOfCameras()
                CameraStreamFormat.AVC -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) 0
                    else AvcCameraPipeline.cameraCount(appContext)
                }
            }
        } catch (_: Exception) {
            0
        }
        return key.cameraIndex in 0 until count
    }

    private fun acquirePipeline(
        key: CameraStreamKey,
        socket: Socket
    ): CameraStreamPipeline? {
        synchronized(sessionChangeLock) {
            if (!running.get()) return null
            cancelPendingPipelineRelease()
            val current = synchronized(stateLock) { activePipeline }
            if (current != null && current.key == key && current.isAlive) {
                synchronized(stateLock) { clients[socket] = current }
                return current
            }

            closeActiveSessionLocked()
            brightness.onIpCameraStarting()
            if (!running.get()) return null
            val newPipeline = createPipeline(key)
            if (!newPipeline.start()) {
                newPipeline.stop()
                brightness.onIpCameraStopped()
                return null
            }
            if (!running.get()) {
                newPipeline.stop()
                return null
            }
            synchronized(stateLock) {
                activePipeline = newPipeline
                clients[socket] = newPipeline
            }
            acquireStreamLocks()
            return newPipeline
        }
    }

    private fun createPipeline(key: CameraStreamKey): CameraStreamPipeline {
        return when (key.format) {
            CameraStreamFormat.MJPEG -> {
                brightness.beginCameraWarmup()
                MjpegCameraPipeline(key, log, brightness::updateLuma)
            }
            CameraStreamFormat.AVC -> AvcCameraPipeline(appContext, key, log)
        }
    }

    private fun acquireAudioPipeline(socket: Socket, autoGain: Boolean): AacAudioPipeline? {
        synchronized(audioSessionChangeLock) {
            if (!running.get() || !canStreamMicrophone()) return null
            if (micBlocked()) return null
            synchronized(stateLock) {
                activeAudioPipeline?.let { pipeline ->
                    // 管线是共用的，自动增益按最后连上来的这一路算（网页上只有一个勾选框）
                    pipeline.autoGain = autoGain
                    audioClients.add(socket)
                    return pipeline
                }
            }

            // 待机语音唤醒常驻占着麦克风，这里自己再开一个 AudioRecord 一定失败：
            // 先让它把麦让出来，再带着重试去开（它 release 是异步的）
            onAudioMicNeeded()
            val pipeline = startAudioPipelineWithRetry(autoGain)
            if (pipeline == null) {
                // 拿不到麦就把借条还回去，不然待机监听会一直哑着
                onAudioMicReleased()
                return null
            }
            if (!running.get()) {
                pipeline.stop()
                onAudioMicReleased()
                return null
            }
            synchronized(stateLock) {
                activeAudioPipeline = pipeline
                audioClients.add(socket)
            }
            acquireStreamLocks()
            return pipeline
        }
    }

    /**
     * 开 `/aac` 的采集管线。第一次基本必然失败：待机监听刚被告知让麦，
     * 但 AudioRecord 是采集线程在退出时异步 release 的，所以隔一会儿重开一次。
     */
    private fun startAudioPipelineWithRetry(autoGain: Boolean): AacAudioPipeline? {
        for (attempt in 1..AUDIO_START_ATTEMPTS) {
            val pipeline = AacAudioPipeline(log, autoGain)
            if (pipeline.start()) return pipeline
            pipeline.stop()
            if (!running.get() || attempt == AUDIO_START_ATTEMPTS) return null
            log("/aac 麦克风还没让出来（尝试 $attempt/$AUDIO_START_ATTEMPTS），${AUDIO_START_RETRY_MS}ms 后重试")
            try {
                Thread.sleep(AUDIO_START_RETRY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun releaseAudioClient(socket: Socket, pipeline: AacAudioPipeline?) {
        if (pipeline == null) return
        synchronized(audioSessionChangeLock) {
            var shouldStop = false
            synchronized(stateLock) {
                audioClients.remove(socket)
                if (activeAudioPipeline === pipeline && audioClients.isEmpty()) {
                    activeAudioPipeline = null
                    shouldStop = true
                }
            }
            if (shouldStop) {
                pipeline.stop()
                releaseStreamLocks()
                // 最后一路走了：麦克风还给待机语音唤醒
                onAudioMicReleased()
            }
        }
    }

    /** 小智要录音了：把 /aac 的推流全部断掉，让出麦克风 */
    fun suspendAudioForExternalUser() {
        closeActiveAudioSession()
    }

    private fun closeActiveAudioSession() {
        synchronized(audioSessionChangeLock) {
            val session = synchronized(stateLock) {
                val pipeline = activeAudioPipeline
                activeAudioPipeline = null
                val sockets = audioClients.toList()
                audioClients.clear()
                Pair(pipeline, sockets)
            }
            session.second.forEach { socket ->
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
            session.first?.let { pipeline ->
                pipeline.stop()
                releaseStreamLocks()
                // 借条要还：这会儿小智会话已经起来了，待机监听自己会判断不该开麦，
                // 不还的话它就一直顶着 micLent 哑着，会话结束也恢复不了
                onAudioMicReleased()
            }
        }
    }

    private fun releaseClient(socket: Socket, pipeline: CameraStreamPipeline?) {
        if (pipeline == null) return
        synchronized(sessionChangeLock) {
            var shouldStop = false
            synchronized(stateLock) {
                clients.remove(socket)
                if (activePipeline === pipeline && clients.values.none { it === pipeline }) {
                    shouldStop = true
                }
            }
            // 不立刻释放相机：保持窗口内重连直接复用同一个 pipeline，不需要重新 open。
            if (shouldStop) schedulePipelineRelease(pipeline)
        }
    }

    private fun schedulePipelineRelease(pipeline: CameraStreamPipeline) {
        cancelPendingPipelineRelease()
        val task = Runnable {
            synchronized(sessionChangeLock) {
                val idle = synchronized(stateLock) {
                    activePipeline === pipeline && clients.values.none { it === pipeline }
                }
                if (idle) {
                    synchronized(stateLock) {
                        if (activePipeline === pipeline) activePipeline = null
                    }
                    log("相机保持结束，释放摄像头")
                    pipeline.stop()
                    releaseStreamLocks()
                    brightness.onIpCameraStopped()
                }
            }
        }
        pendingPipelineRelease = task
        ensureReleaseHandler().postDelayed(task, CAMERA_WARM_KEEP_MS)
    }

    private fun ensureReleaseHandler(): Handler {
        val existing = releaseHandler
        if (existing != null) return existing
        val thread = HandlerThread("camera-release").apply { start() }
        val handler = Handler(thread.looper)
        releaseThread = thread
        releaseHandler = handler
        return handler
    }

    private fun cancelPendingPipelineRelease() {
        val task = pendingPipelineRelease ?: return
        pendingPipelineRelease = null
        releaseHandler?.removeCallbacks(task)
    }

    private fun closeActiveSession() {
        synchronized(sessionChangeLock) {
            closeActiveSessionLocked()
        }
    }

    private fun closeActiveSessionLocked() {
        val session = synchronized(stateLock) {
            val pipeline = activePipeline
            activePipeline = null
            val sockets = clients.keys.toList()
            clients.clear()
            Pair(pipeline, sockets)
        }
        session.second.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        val pipeline = session.first
        if (pipeline != null) {
            pipeline.stop()
            brightness.onIpCameraStopped()
            releaseStreamLocks()
        }
    }

    private fun streamMjpeg(socket: Socket, pipeline: CameraStreamPipeline) {
        val output = socket.getOutputStream()
        output.write(
            ("HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n")
                .toByteArray(HTTP_CHARSET)
        )
        output.flush()

        var sequence = 0L
        while (running.get() && !socket.isClosed) {
            val packet = pipeline.awaitPacket(sequence) ?: break
            sequence = packet.sequence
            output.write("--frame\r\n".toByteArray(HTTP_CHARSET))
            output.write("Content-Type: image/jpeg\r\n".toByteArray(HTTP_CHARSET))
            output.write("Content-Length: ${packet.data.size}\r\n\r\n".toByteArray(HTTP_CHARSET))
            output.write(packet.data)
            output.write("\r\n".toByteArray(HTTP_CHARSET))
            output.flush()
        }
    }

    private fun streamAvc(
        socket: Socket,
        pipeline: CameraStreamPipeline,
        config: AvcStreamConfig
    ) {
        val muxer = FragmentedMp4Muxer(config)
        val output = socket.getOutputStream()
        output.write(
            ("HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Type: video/mp4\r\n" +
                "X-Video-Codec: ${config.codecString}\r\n\r\n")
                .toByteArray(HTTP_CHARSET)
        )
        output.write(muxer.initializationSegment())
        output.flush()

        // 不补发队列里积压的历史帧：新客户端从连上之后的第一个关键帧开始，否则播放器要一直追赶落后的时间。
        pipeline.requestKeyFrame()
        var sequence = pipeline.latestSequence()
        var started = false
        while (running.get() && !socket.isClosed) {
            val packet = pipeline.awaitPacket(sequence) ?: break
            sequence = packet.sequence
            if (!started) {
                if (!packet.keyFrame) continue
                started = true
            }
            val fragment = muxer.mediaFragment(packet) ?: continue
            output.write(fragment)
            output.flush()
        }
    }

    private fun streamAac(socket: Socket, pipeline: AacAudioPipeline) {
        val config = pipeline.config
        val muxer = FragmentedAacMp4Muxer(config)
        val output = socket.getOutputStream()
        output.write(
            ("HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Type: audio/mp4\r\n" +
                "X-Audio-Codec: ${config.codecString}\r\n\r\n")
                .toByteArray(HTTP_CHARSET)
        )
        output.write(muxer.initializationSegment())
        output.flush()

        var sequence = 0L
        while (running.get() && !socket.isClosed) {
            val packet = pipeline.awaitPacket(sequence) ?: break
            sequence = packet.sequence
            output.write(muxer.mediaFragment(packet))
            output.flush()
        }
    }

    private fun writePlayerPage(socket: Socket) {
        val inject = (if (meBgCamCtrl.enabled) meBgCamCtrl.playerUi() else "") +
            (if (meAmpeWheelCtrl.enabled) meAmpeWheelCtrl.playerUi() else "")
        val page = if (inject.isEmpty()) PLAYER_PAGE
        else PLAYER_PAGE.replace("</body>", "$inject\n</body>")
        val body = page.toByteArray(HTML_CHARSET)
        val header = "HTTP/1.0 200 OK\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-cache, no-store\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(header.toByteArray(HTTP_CHARSET))
        output.write(body)
        output.flush()
    }

    private fun writeEmptyResponse(socket: Socket, status: Int, reason: String) {
        val response = "HTTP/1.0 $status $reason\r\n" +
            "Connection: close\r\n" +
            "Content-Length: 0\r\n\r\n"
        socket.getOutputStream().write(response.toByteArray(HTTP_CHARSET))
        socket.getOutputStream().flush()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireStreamLocks() {
        synchronized(streamLockState) {
            streamLockUsers++
            if (streamLockUsers > 1) return
            if (wakeLock == null) {
                try {
                    wakeLock = (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
                        .newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "workDayAlarmClock:CameraStream"
                        ).apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                } catch (e: Exception) {
                    log("摄像头CPU唤醒锁获取失败：${e.message}")
                }
            }
            if (wifiLock == null) {
                try {
                    wifiLock = (appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                        .createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            "workDayAlarmClock:CameraStream"
                        ).apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                } catch (e: Exception) {
                    log("摄像头Wi-Fi锁获取失败：${e.message}")
                }
            }
        }
    }

    private fun releaseStreamLocks() {
        synchronized(streamLockState) {
            if (streamLockUsers == 0) return
            streamLockUsers--
            if (streamLockUsers > 0) return
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Exception) {
            }
            wakeLock = null
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {
            }
            wifiLock = null
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireHighPerfWifiLock() {
        synchronized(streamLockState) {
            highPerfLockUsers++
            if (highPerfLockUsers > 1) return
            if (highPerfWifiLock == null) {
                try {
                    highPerfWifiLock = (appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                        .createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            "workDayAlarmClock:HighPerfWifi"
                        ).apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                } catch (e: Exception) {
                    log("高性能Wi-Fi锁获取失败：${e.message}")
                }
            }
        }
    }

    private fun releaseHighPerfWifiLock() {
        synchronized(streamLockState) {
            if (highPerfLockUsers == 0) return
            highPerfLockUsers--
            if (highPerfLockUsers > 0) return
            try {
                if (highPerfWifiLock?.isHeld == true) highPerfWifiLock?.release()
            } catch (_: Exception) {
            }
            highPerfWifiLock = null
        }
    }

    private val PLAYER_PAGE = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>咩IP摄像头</title>
<style>
*{box-sizing:border-box}body{font-family:sans-serif;max-width:1100px;margin:0 auto;padding:16px;background:#000;color:#eee}
#controls{display:flex;flex-wrap:wrap;gap:8px;align-items:flex-end}.field{display:flex;flex:1 1 180px;min-width:0;flex-direction:column;gap:4px;font-size:14px;color:#bbb}
input,select,button{width:100%;min-height:42px;font:inherit;font-size:16px;padding:8px 10px;border:1px solid #555;border-radius:4px}input,select{background:#222;color:#eee}
select{-webkit-appearance:none;appearance:none;background-image:url("data:image/svg+xml;charset=utf8,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='%23aaa'%3E%3Cpath d='M7 10l5 5 5-5z'/%3E%3C/svg%3E");background-repeat:no-repeat;background-position:right 8px center;background-size:16px;padding-right:26px}
button{flex:0 1 110px;cursor:pointer;background:#333;color:#eee}button[type=submit]{background:#1769aa;border-color:#278bd2}
#modes{display:flex;flex-wrap:wrap;gap:14px;align-items:center;min-height:42px;padding:0 8px}.mode{display:flex;gap:7px;align-items:center;color:#eee;font-size:16px}.mode input{width:20px;min-height:20px;margin:0;padding:0}
#videoFrame{width:100%;max-width:100vw;max-height:100vh;aspect-ratio:16/9;margin:16px auto 0;display:flex;align-items:center;justify-content:center;overflow:hidden;background:#000}
video,#mjpeg{display:block;width:100%;height:100%;object-fit:contain;transform-origin:center center}audio{display:block;width:100%;margin-top:12px}
.status{color:#aaa;margin-top:8px;min-height:1.4em}[hidden]{display:none!important}
.streamurl{margin:16px auto 0;padding:8px 10px;background:#111;border:1px solid #333;border-radius:4px;color:#9cdcfe;font-family:monospace;font-size:13px;line-height:1.5;word-break:break-all;user-select:all;-webkit-user-select:all;cursor:text}
@media (max-width:520px){body{padding:10px}#controls{display:grid;grid-template-columns:1fr 1fr;gap:8px}.field,#modes{grid-column:span 2}button{flex:auto;width:auto}#videoFrame{margin-top:10px}}
</style>
</head>
<body>
<form id="controls">
<label class="field">密码 <input id="password" type="text" autocomplete="off"></label>
<label class="field">摄像头 <input id="camera" type="number" min="1" value="1"></label>
<label class="field">分辨率档位 <select id="resolution"><option value="0">自动</option></select></label>
<div id="modes">
<label class="mode"><input id="playVideo" type="checkbox" checked>视频</label>
<label class="mode"><input id="forceMjpeg" type="checkbox">MJPG</label>
<label class="mode"><input id="playAudio" type="checkbox" checked>声音</label>
<label class="mode"><input id="autoGain" type="checkbox" checked>自动增益</label>
</div>
<button id="playStop" type="submit">播放</button>
<button id="rotate" type="button" aria-label="旋转画面">旋转 0°</button>
</form>
<div id="streamUrl" class="streamurl" hidden></div>
<div id="videoFrame"><video id="video" controls autoplay muted playsinline></video></div>
<div id="videoStatus" class="status"></div>
<audio id="audio" controls autoplay></audio>
<div id="audioStatus" class="status"></div>
<script>
const video=document.getElementById('video'),audio=document.getElementById('audio');
const videoFrame=document.getElementById('videoFrame'),form=document.getElementById('controls');
const playStopButton=document.getElementById('playStop'),rotateButton=document.getElementById('rotate');
const videoStatus=document.getElementById('videoStatus'),audioStatus=document.getElementById('audioStatus');
const playVideo=document.getElementById('playVideo'),playAudio=document.getElementById('playAudio');
const autoGainBox=document.getElementById('autoGain');
const forceMjpeg=document.getElementById('forceMjpeg'),resolutionSelect=document.getElementById('resolution');
const streamUrlBox=document.getElementById('streamUrl');
let runId=0,rotation=0,playbackActive=false,mjpegImage=null;
let videoAbort=null,videoRetry=null,videoUrl=null,audioAbort=null,audioRetry=null,audioUrl=null;
let cameraInfo=null,infoAbort=null,restoreResolution=null;
function setVideoStatus(value){videoStatus.textContent=value;}
function setStreamUrl(path){
  if(!path){streamUrlBox.textContent='';streamUrlBox.hidden=true;return;}
  streamUrlBox.textContent=location.protocol+'//'+location.host+path;streamUrlBox.hidden=false;
}
function setAudioStatus(value){audioStatus.textContent=value;}
function setPlaybackState(active){playbackActive=active;playStopButton.textContent=active?'停止':'播放';}
function waitEvent(target,event,signal){
  return new Promise((resolve,reject)=>{
    let timer;
    const cleanup=()=>{clearTimeout(timer);target.removeEventListener(event,done);target.removeEventListener('error',failed);if(signal)signal.removeEventListener('abort',aborted);};
    const done=()=>{cleanup();resolve();},failed=()=>{cleanup();reject(new Error('媒体数据解析失败'));};
    const aborted=()=>{cleanup();reject(signal.reason||new DOMException('已停止','AbortError'));};
    target.addEventListener(event,done,{once:true});target.addEventListener('error',failed,{once:true});
    if(signal){signal.addEventListener('abort',aborted,{once:true});if(signal.aborted){aborted();return;}}
    timer=setTimeout(()=>{cleanup();reject(new Error('等待 '+event+' 超时'));},15000);
  });
}
function mediaSourceClass(){return window.ManagedMediaSource||window.MediaSource;}
function requestPlayback(media,id,setStatus){
  media.play().catch(error=>{
    if(id!==runId||error.name==='AbortError')return;
    setStatus(error.name==='NotAllowedError'?'浏览器阻止了自动播放，请点击下方播放器的播放按钮':'播放失败：'+error.message);
  });
}
function openMediaSource(media,Source,signal){
  media.disableRemotePlayback=true;
  const source=new Source(),url=URL.createObjectURL(source);
  const opened=waitEvent(source,'sourceopen',signal);
  media.src=url;
  return {source,url,opened};
}
async function appendChunk(media,sourceBuffer,data,signal){
  if(!data||!data.byteLength)return;
  while(sourceBuffer.updating)await waitEvent(sourceBuffer,'updateend',signal);
  if(signal.aborted)throw signal.reason||new DOMException('已停止','AbortError');
  sourceBuffer.appendBuffer(data);
  await waitEvent(sourceBuffer,'updateend',signal);
  if(media.buffered.length&&media.currentTime>10&&!sourceBuffer.updating){
    const removeEnd=media.currentTime-10;
    if(removeEnd>media.buffered.start(0)){sourceBuffer.remove(0,removeEnd);await waitEvent(sourceBuffer,'updateend',signal);}
  }
}
function clearVideo(){
  if(videoRetry){clearTimeout(videoRetry);videoRetry=null;}
  if(videoAbort){videoAbort.abort();videoAbort=null;}
  if(mjpegImage){mjpegImage.remove();mjpegImage=null;}
  video.onerror=null;video.onplaying=null;video.pause();video.removeAttribute('src');video.load();video.style.display='block';
  if(videoUrl){URL.revokeObjectURL(videoUrl);videoUrl=null;}
}
function clearAudio(){
  if(audioRetry){clearTimeout(audioRetry);audioRetry=null;}
  if(audioAbort){audioAbort.abort();audioAbort=null;}
  audio.onerror=null;audio.onplaying=null;audio.pause();audio.removeAttribute('src');audio.load();
  if(audioUrl){URL.revokeObjectURL(audioUrl);audioUrl=null;}
}
function stopPlayback(showStatus){
  runId++;setPlaybackState(false);clearVideo();clearAudio();setStreamUrl('');
  if(showStatus){setVideoStatus(playVideo.checked?'已停止':'');setAudioStatus(playAudio.checked?'已停止':'');}
}
function updateVideoShape(){
  const width=video.videoWidth||16,height=video.videoHeight||9,rotated=rotation%180!==0;
  videoFrame.style.aspectRatio=(rotated?height/width:width/height)+' / 1';
  video.style.width=rotated?(width/height*100)+'%':'100%';
  video.style.height=rotated?(height/width*100)+'%':'100%';
  video.style.transform='rotate('+rotation+'deg)';rotateButton.textContent='旋转 '+rotation+'°';
}
function levelSize(list,level){
  for(let i=0;i<list.length;i++){if(String(list[i].level)===String(level))return list[i];}
  return null;
}
function currentLevels(){
  if(!cameraInfo)return [];
  return (forceMjpeg.checked?cameraInfo.mjpeg:cameraInfo.avc)||[];
}
function fillResolutionOptions(){
  const list=currentLevels();
  if(!list.length)return;
  const keepValue=resolutionSelect.value;
  while(resolutionSelect.options.length>1)resolutionSelect.remove(1);
  let matched='0';
  for(let i=0;i<list.length;i++){
    const option=document.createElement('option');
    option.value=String(list[i].level);
    option.textContent=list[i].level+'：'+list[i].width+'×'+list[i].height;
    resolutionSelect.appendChild(option);
  }
  if(keepValue!=='0'&&levelSize(list,keepValue))matched=keepValue;
  resolutionSelect.value=matched;
  if(restoreResolution!==null){
    if(restoreResolution==='0'||levelSize(list,restoreResolution))resolutionSelect.value=restoreResolution;
    restoreResolution=null;
  }
}
async function loadCameraInfo(){
  if(infoAbort)infoAbort.abort();
  const controller=new AbortController();infoAbort=controller;
  const password=document.getElementById('password').value.trim().replace(/^\/+|\/+$/g,'');
  const camera=parseInt(document.getElementById('camera').value,10);
  if(!Number.isInteger(camera)||camera<1)return;
  const prefix=password?encodeURIComponent(password)+'/':'';
  try{
    const response=await fetch('/'+prefix+'caminfo?camera='+camera,{cache:'no-store',signal:controller.signal});
    if(controller.signal.aborted||!response.ok)return;
    const result=await response.json();
    if(controller.signal.aborted)return;
    cameraInfo=result;
    if(Number.isInteger(result.cameras)&&result.cameras>=1)document.getElementById('camera').max=String(result.cameras);
    if(result.avcSupported!==true||!result.avc||!result.avc.length)forceMjpeg.checked=true;
    fillResolutionOptions();
  }catch(error){}
}
function showMjpegFallback(id,password,camera,resolution,reason){
  if(id!==runId)return;
  clearVideo();video.style.display='none';
  const prefix=password?encodeURIComponent(password)+'/':'',resolutionPath=resolution===null?'':'/'+encodeURIComponent(resolution);
  mjpegImage=document.createElement('img');mjpegImage.id='mjpeg';mjpegImage.alt='MJPEG摄像头画面';
  const detail=reason?'（'+reason+'）':'';
  mjpegImage.onload=()=>setVideoStatus('正在使用MJPEG播放摄像头 '+camera+(resolution===null?' 自动':' 档位'+resolution)+detail);
  mjpegImage.onerror=()=>setVideoStatus('MJPEG摄像头开启失败，请确保设备亮屏');
  const src='/'+prefix+encodeURIComponent(camera)+resolutionPath;
  mjpegImage.src=src;setStreamUrl(src);
  videoFrame.appendChild(mjpegImage);
  setVideoStatus('正在切换到MJPEG ...'+detail);
}
async function getAvcCapability(password,signal){
  const prefix=password?encodeURIComponent(password)+'/':'';
  const response=await fetch('/'+prefix+'avc/capability',{cache:'no-store',signal});
  if(response.status===404)return 'password-error';
  if(!response.ok)throw new Error('能力检测 HTTP '+response.status);
  const result=await response.json();return result&&result.supported===true?'supported':'unsupported';
}
async function connectVideo(id,password,camera,resolution){
  if(id!==runId)return;
  clearVideo();
  if(forceMjpeg.checked){showMjpegFallback(id,password,camera,resolution,'已选择MJPG');return;}
  const controller=new AbortController();videoAbort=controller;
  const signal=controller.signal;
  setVideoStatus('正在连接 AVC 摄像头 ...');
  try{
    const capability=await getAvcCapability(password,signal);if(id!==runId)return;
    if(capability==='password-error'){setVideoStatus('密码错误');return;}
    if(capability!=='supported'){showMjpegFallback(id,password,camera,resolution,'设备 AVC 编码器不可用');return;}
    const Source=mediaSourceClass();
    if(!Source){showMjpegFallback(id,password,camera,resolution,'浏览器不支持 MediaSource / ManagedMediaSource');return;}
    const prefix=password?encodeURIComponent(password)+'/':'',resolutionPath=resolution===null?'':'/'+encodeURIComponent(resolution);
    const path='/'+prefix+'avc/'+encodeURIComponent(camera)+resolutionPath;
    setStreamUrl(path);
    const session=openMediaSource(video,Source,signal);videoUrl=session.url;
    video.onerror=()=>controller.abort(new Error('视频解码失败：'+(video.error?video.error.code:'未知错误')));
    video.onplaying=()=>{if(id===runId)setVideoStatus('正在播放 AVC 摄像头 '+camera+(resolution===null?' 自动':' 档位'+resolution));};
    requestPlayback(video,id,setVideoStatus);
    await session.opened;if(id!==runId)return;
    const response=await fetch(path,{cache:'no-store',signal});
    if(!response.ok){const error=new Error('HTTP '+response.status);error.status=response.status;throw error;}
    const codec=response.headers.get('X-Video-Codec'),mime='video/mp4; codecs="'+codec+'"';
    if(!codec||!Source.isTypeSupported(mime))throw new Error('浏览器不支持视频编码 '+codec);
    const sourceBuffer=session.source.addSourceBuffer(mime),reader=response.body.getReader();
    while(id===runId){const item=await reader.read();if(item.done)throw new Error('视频连接已结束');await appendChunk(video,sourceBuffer,item.value,signal);if(video.paused)requestPlayback(video,id,setVideoStatus);}
  }catch(error){
    if(id!==runId||error.name==='AbortError')return;
    if(error.status===404){clearVideo();setVideoStatus('摄像头路径无效或密码错误');return;}
    if(error.status===503||String(error.message||'').indexOf('不支持视频编码')>=0){showMjpegFallback(id,password,camera,resolution,error.message);return;}
    clearVideo();setVideoStatus('AVC摄像头开启失败，请确保设备亮屏，2秒后重试：'+error.message);videoRetry=setTimeout(()=>connectVideo(id,password,camera,resolution),2000);
  }
}
async function connectAudio(id,password){
  if(id!==runId)return;
  clearAudio();const Source=mediaSourceClass();
  if(!Source){setAudioStatus('浏览器不支持 MediaSource / ManagedMediaSource，无法播放 AAC 实时音频');return;}
  const controller=new AbortController();audioAbort=controller;const signal=controller.signal;
  const prefix=password?encodeURIComponent(password)+'/':'',path='/'+prefix+'aac'+(autoGainBox.checked?'?ag=1':'');
  setAudioStatus('正在连接 AAC 麦克风 ...');
  try{
    const session=openMediaSource(audio,Source,signal);audioUrl=session.url;
    audio.onerror=()=>controller.abort(new Error('音频解码失败：'+(audio.error?audio.error.code:'未知错误')));
    audio.onplaying=()=>{if(id===runId)setAudioStatus('正在播放 AAC 麦克风声音');};
    // 首次 play 保留在用户点击的同步调用栈中，避免丢失 Safari 的播放授权。
    requestPlayback(audio,id,setAudioStatus);
    await session.opened;if(id!==runId)return;
    const response=await fetch(path,{cache:'no-store',signal});
    if(response.status===204){clearAudio();setAudioStatus('麦克风未授权，当前无声音');return;}
    if(!response.ok){const error=new Error('HTTP '+response.status);error.status=response.status;throw error;}
    const codec=response.headers.get('X-Audio-Codec')||'mp4a.40.2',mime='audio/mp4; codecs="'+codec+'"';
    if(!Source.isTypeSupported(mime))throw new Error('浏览器不支持 '+mime);
    const sourceBuffer=session.source.addSourceBuffer(mime),reader=response.body.getReader();
    while(id===runId){const item=await reader.read();if(item.done)throw new Error('音频连接已结束');await appendChunk(audio,sourceBuffer,item.value,signal);if(audio.paused)requestPlayback(audio,id,setAudioStatus);}
  }catch(error){
    if(id!==runId||error.name==='AbortError')return;
    clearAudio();
    if(error.status===404){setAudioStatus('密码错误');return;}
    if(error.status===503){setAudioStatus('麦克风暂时不可用');return;}
    if(String(error.message||'').indexOf('浏览器不支持')>=0){setAudioStatus(error.message);return;}
    setAudioStatus('音频开启失败，请确保设备亮屏，2秒后重试：'+error.message);audioRetry=setTimeout(()=>connectAudio(id,password),2000);
  }
}
form.addEventListener('submit',event=>{
  event.preventDefault();if(playbackActive){stopPlayback(true);return;}
  const password=document.getElementById('password').value.trim().replace(/^\/+|\/+$/g,'');
  const camera=parseInt(document.getElementById('camera').value,10),resolutionText=resolutionSelect.value;
  const resolution=(!resolutionText||resolutionText==='0')?null:Number(resolutionText),withVideo=playVideo.checked,withAudio=playAudio.checked;
  if(!withVideo&&!withAudio){setVideoStatus('请至少选择视频或声音');setAudioStatus('');return;}
  if(withVideo&&(!Number.isInteger(camera)||camera<1)){setVideoStatus('摄像头编号无效');return;}
  if(withVideo&&resolution!==null&&(!Number.isInteger(resolution)||resolution<1)){setVideoStatus('分辨率档位无效');return;}
  try{
    localStorage.setItem('cameraPassword',password);localStorage.setItem('cameraNumber',String(camera));
    localStorage.setItem('cameraResolution',resolution===null?'0':String(resolution));
    localStorage.setItem('cameraForceMjpeg',String(forceMjpeg.checked));
    localStorage.setItem('cameraPlayVideo',String(withVideo));localStorage.setItem('cameraPlayAudio',String(withAudio));
    localStorage.setItem('cameraAutoGain',String(autoGainBox.checked));
  }catch(error){}
  videoFrame.hidden=!withVideo;videoStatus.hidden=!withVideo;rotateButton.disabled=!withVideo;
  audio.hidden=!withAudio;audioStatus.hidden=!withAudio;setVideoStatus('');setAudioStatus('');setPlaybackState(true);
  const id=runId;if(withVideo)connectVideo(id,password,camera,resolution);if(withAudio)connectAudio(id,password);
});
rotateButton.addEventListener('click',()=>{rotation=(rotation+90)%360;updateVideoShape();});video.addEventListener('loadedmetadata',updateVideoShape);
try{
  const savedPassword=localStorage.getItem('cameraPassword'),savedCamera=localStorage.getItem('cameraNumber'),savedResolution=localStorage.getItem('cameraResolution');
  const savedVideo=localStorage.getItem('cameraPlayVideo'),savedAudio=localStorage.getItem('cameraPlayAudio'),savedForce=localStorage.getItem('cameraForceMjpeg');
  const savedAutoGain=localStorage.getItem('cameraAutoGain');
  if(savedPassword!==null)document.getElementById('password').value=savedPassword;
  if(savedCamera!==null&&/^[1-9][0-9]*$/.test(savedCamera))document.getElementById('camera').value=savedCamera;
  if(savedResolution!==null&&/^[0-9]+$/.test(savedResolution))restoreResolution=savedResolution;
  if(savedForce!==null)forceMjpeg.checked=savedForce==='true';
  if(savedVideo!==null)playVideo.checked=savedVideo==='true';if(savedAudio!==null)playAudio.checked=savedAudio==='true';
  if(savedAutoGain!==null)autoGainBox.checked=savedAutoGain==='true';
}catch(error){}
forceMjpeg.addEventListener('change',fillResolutionOptions);
document.getElementById('password').addEventListener('change',loadCameraInfo);
document.getElementById('camera').addEventListener('change',loadCameraInfo);
updateVideoShape();loadCameraInfo();
</script>
</body>
</html>
"""
}
