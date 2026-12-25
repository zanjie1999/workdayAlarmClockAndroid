package com.zyyme.workdayalarmclock

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 默认播放器（API 16+）：MediaExtractor 解封装 -> MediaCodec 解码 -> PlayerEq -> AudioTrack。
 * 均衡器关闭或全中性时 PlayerEq 直接旁路。
 * 解码线程独占中间状态，控制方法只改 volatile 标记。
 */
@Suppress("DEPRECATION")
class MePlayer(
    context: Context,
    private val url: String,
    settings: PlayerEq.Settings,
    private val userAgent: String,
    private val listener: Listener
) {
    interface Listener {
        fun onPrepared(player: MePlayer, durationMs: Int)
        fun onCompletion(player: MePlayer)
        fun onError(player: MePlayer, message: String)
    }

    private val appContext = context.applicationContext
    private val eq = PlayerEq(settings)
    private val thread = Thread({ decodeLoop() }, "me-player").apply { isDaemon = true }

    @Volatile private var released = false
    @Volatile private var playing = false
    /** 暂停等待时用 wait/notify 立刻唤醒，避免 5ms 轮询误差 */
    private val wakeLock = Object()
    @Volatile private var pendingSeekMs = -1
    @Volatile private var newSettings: PlayerEq.Settings? = null
    @Volatile private var volume = 1.0f
    @Volatile private var durationMs = 0
    @Volatile private var sampleRate = 0
    @Volatile private var seekBaseMs = 0
    @Volatile private var framesWritten = 0L
    @Volatile private var playedBaseFrames = 0

    // 以下三个字段只在解码线程读写
    private var trackBufferBytes = 0     // 当前 AudioTrack 缓冲区大小（字节）
    private var prefillBytes = 0         // 本次 seek 后、起播前预先写入 AudioTrack 的字节数
    private var trackStarted = false     // 当前 AudioTrack 自创建/seek 后是否已经 play 过

    @Volatile private var audioTrack: AudioTrack? = null
    private var appliedVolume = -1f
    private var channels = 2
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var pcmScratch = ShortArray(4096)

    // 播放响度 → 云米灯环；非云米设备时 ledOn=false，下面整条逻辑都不执行
    private val ledOn = MeViomiLed.available
    private val ledLock = Object()
    private val ledQueue = ArrayDeque<Long>()
    @Volatile private var ledPosted = -1
    private var ledThread: Thread? = null

    init {
        if (ledOn) startLedThread()
        thread.start()
    }

    fun start() {
        playing = true
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun pause() {
        playing = false
        stopLed()
    }

    fun seekTo(ms: Int) {
        pendingSeekMs = ms.coerceAtLeast(0)
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    private fun waitPausedTick() {
        synchronized(wakeLock) {
            try {
                wakeLock.wait(5)
            } catch (_: InterruptedException) {
            }
        }
    }

    fun setVolume(v: Float) {
        volume = v
    }

    /** 均衡器参数热更新，解码线程在下一轮循环里应用 */
    fun updateSettings(settings: PlayerEq.Settings) {
        newSettings = settings
    }

    fun currentPosition(): Int {
        val rate = sampleRate
        val track = audioTrack
        if (rate <= 0 || track == null) return seekBaseMs
        val head = try {
            track.playbackHeadPosition
        } catch (_: Exception) {
            return seekBaseMs
        }
        val played = (head - playedBaseFrames).coerceAtLeast(0)
        val pos = seekBaseMs + (played.toLong() * 1000L / rate).toInt()
        return if (durationMs > 0) min(pos, durationMs) else pos
    }

    fun release() {
        released = true
        synchronized(wakeLock) { wakeLock.notifyAll() }
        ledThread?.interrupt()
        try {
            thread.join(1000)
        } catch (_: InterruptedException) {
        }
    }

    private fun decodeLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            val ex = MediaExtractor()
            extractor = ex
            setDataSource(ex, url)

            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw IOException("没有音频轨道")
            ex.selectTrack(trackIndex)

            durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1000L).toInt().coerceAtLeast(0)
            } else {
                0
            }
            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = format.getString(MediaFormat.KEY_MIME)!!

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var prepared = false

            while (!released) {
                val updated = newSettings
                if (updated != null) {
                    newSettings = null
                    eq.applySettings(updated)
                }
                val seekMs = pendingSeekMs
                if (seekMs >= 0) {
                    pendingSeekMs = -1
                    doSeek(ex, dec, seekMs)
                    inputDone = false
                    continue
                }
                syncAudio()
                if (!playing && prepared) {
                    // 还没起播时也先把开头一段解码塞进 AudioTrack 缓冲（预填满一半或已起播过就停），
                    // 这样起播时 play() 直接出声，不用等解码和缓冲填充
                    if (trackStarted || prefillBytes >= prefillTargetBytes()) {
                        waitPausedTick()
                        continue
                    }
                }

                if (!inputDone) {
                    val inIndex = dec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = dec.inputBuffers[inIndex]
                        inBuf.clear()
                        val size = ex.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIndex, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }

                val outIndex = dec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    val sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmEncoding = if (of.containsKey("pcm-encoding")) {
                        of.getInteger("pcm-encoding")
                    } else {
                        AudioFormat.ENCODING_PCM_16BIT
                    }
                    val changed = sr != sampleRate || ch != channels
                    if (audioTrack != null && changed) {
                        val oldPos = currentPosition()
                        sampleRate = sr
                        channels = ch
                        recreateAudioTrack()
                        seekBaseMs = oldPos
                        framesWritten = 0L
                        if (ledOn) {
                            synchronized(ledLock) {
                                ledQueue.clear()
                                ledPosted = -1
                            }
                        }
                    } else {
                        sampleRate = sr
                        channels = ch
                    }
                    continue
                }
                if (outIndex < 0) continue

                val outBuf = dec.outputBuffers[outIndex]
                if (!prepared) {
                    ensureAudioTrack()
                    prepared = true
                    listener.onPrepared(this, durationMs)
                }
                val flags = info.flags
                if (info.size > 0 && (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    outBuf.clear()
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val count = convertToS16(outBuf)
                    if (count > 0 && (channels == 1 || channels == 2)) {
                        val frames = count / channels
                        if (frames > 0) {
                            val lit = if (ledOn) feedLed(pcmScratch, count) else -1
                            eq.process(pcmScratch, frames, channels)
                            writeSamples(pcmScratch, frames * channels)
                            if (lit >= 0) {
                                // 记录这一块声音在曲目中的位置，等播放头到达时再亮灯
                                postLed(lit, (framesWritten - (frames shr 1)).coerceAtLeast(0L))
                            }
                        }
                    }
                }
                dec.releaseOutputBuffer(outIndex, false)

                if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    // 等 AudioTrack 里缓存的声音放完
                    while (!released && !playing) sleepQuietly(10)
                    val track = audioTrack
                    if (track != null) {
                        while (!released) {
                            val head = try {
                                track.playbackHeadPosition
                            } catch (_: Exception) {
                                break
                            }
                            if ((head - playedBaseFrames).toLong() >= framesWritten) break
                            sleepQuietly(10)
                        }
                    }
                    if (!released) {
                        sleepQuietly(100)
                        if (!released) listener.onCompletion(this)
                    }
                    break
                }
            }
        } catch (e: Exception) {
            if (!released) listener.onError(this, e.message ?: "播放失败")
        } finally {
            stopLed()
            try {
                audioTrack?.release()
            } catch (_: Exception) {
            }
            audioTrack = null
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun setDataSource(extractor: MediaExtractor, url: String) {
        if (url.startsWith("./")) {
            extractor.setDataSource(appContext.filesDir.absolutePath + "/" + url)
        } else if (url.startsWith("http://") || url.startsWith("https://")) {
            extractor.setDataSource(appContext, Uri.parse(url), hashMapOf("User-Agent" to userAgent))
        } else {
            extractor.setDataSource(url)
        }
    }

    private fun ensureAudioTrack() {
        val sr = sampleRate
        val ch = channels
        if (sr <= 0 || ch < 1 || ch > 2) throw IOException("不支持的音频参数 ${sr}Hz ${ch}ch")
        val channelMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sr, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw IOException("AudioTrack 初始化失败")
        // 约 0.5s 缓冲，弱机上抗调度抖动/网络卡顿（16bit 每秒字节数 = sr * ch）
        val track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sr,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf * 2, sr * ch),
            AudioTrack.MODE_STREAM
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IOException("AudioTrack 初始化失败")
        }
        audioTrack = track
        trackBufferBytes = max(minBuf * 2, sr * ch)
        prefillBytes = 0
        trackStarted = false
        appliedVolume = -1f
        playedBaseFrames = 0
        eq.setSampleRate(sr.toDouble())
    }

    private fun recreateAudioTrack() {
        try {
            audioTrack?.pause()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        ensureAudioTrack()
    }

    private fun syncAudio() {
        val track = audioTrack ?: return
        try {
            if (playing) {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                trackStarted = true
            } else {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                stopLed()
            }
            val v = volume
            if (v != appliedVolume) {
                track.setStereoVolume(v, v)
                appliedVolume = v
            }
        } catch (_: IllegalStateException) {
        }
    }

    private fun doSeek(extractor: MediaExtractor, codec: MediaCodec, ms: Int) {
        extractor.seekTo(ms * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        codec.flush()
        val track = audioTrack
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                track.flush()
            } catch (_: Exception) {
            }
        }
        eq.reset()
        seekBaseMs = ms
        framesWritten = 0L
        prefillBytes = 0
        trackStarted = false
        playedBaseFrames = if (track != null) {
            try {
                track.playbackHeadPosition
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }
        if (ledOn) {
            synchronized(ledLock) {
                ledQueue.clear()
                ledPosted = -1
            }
        }
    }

    // 预填目标：缓冲区的一半（按帧对齐），留一半余量保证暂停态写入不会卡死
    private fun prefillTargetBytes(): Int {
        val frameBytes = channels * 2
        val half = trackBufferBytes / 2
        if (frameBytes <= 0) return half
        return half - half % frameBytes
    }

    private fun writeSamples(pcm: ShortArray, count: Int) {
        val track = audioTrack ?: return
        var offset = 0
        while (offset < count && !released) {
            if (pendingSeekMs >= 0) return
            if (!playing) {
                syncAudio()
                if (trackStarted) {
                    waitPausedTick()
                    continue
                }
                // 起播前预填：AudioTrack 还没 play，数据先囤着，起播即刻出声。
                // 调用方保证总量不超过缓冲一半（见 decodeLoop 的 prefillTargetBytes 判断）
                val n = track.write(pcm, offset, count - offset)
                if (n < 0) throw IllegalStateException("AudioTrack 写入失败 $n")
                if (n == 0) {
                    sleepQuietly(5)
                    continue
                }
                offset += n
                framesWritten += (n / channels).toLong()
                prefillBytes += n * 2
                continue
            }
            syncAudio()
            // 整块写入，减少 JNI 调用和 MTK 系统日志刷屏
            val n = track.write(pcm, offset, count - offset)
            if (n < 0) throw IllegalStateException("AudioTrack 写入失败 $n")
            if (n == 0) {
                sleepQuietly(5)
                continue
            }
            offset += n
            framesWritten += (n / channels).toLong()
        }
    }

    private fun convertToS16(buf: ByteBuffer): Int {
        buf.order(ByteOrder.LITTLE_ENDIAN)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val sb = buf.asShortBuffer()
                val n = sb.remaining()
                if (pcmScratch.size < n) pcmScratch = ShortArray(n)
                sb.get(pcmScratch, 0, n)
                n
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = buf.asFloatBuffer()
                val n = fb.remaining()
                if (pcmScratch.size < n) pcmScratch = ShortArray(n)
                for (i in 0 until n) {
                    val v = fb.get() * 32767.0
                    pcmScratch[i] = when {
                        v > 32767.0 -> 32767
                        v < -32768.0 -> -32768
                        else -> Math.round(v).toInt().toShort()
                    }
                }
                n
            }
            else -> throw IOException("不支持的PCM编码 $pcmEncoding")
        }
    }

    /**
     * 播放响度跟灯：每个解码块直接算一次平均振幅（再乘当前播放音量），
     * 只做整数运算、每 4 个采样取 1 个；返回应亮的颗数，不在这里写灯。
     * 返回 -1 表示当前不播放/无有效采样。
     */
    private fun feedLed(pcm: ShortArray, count: Int): Int {
        if (!playing) return -1
        var sum = 0
        var samples = 0
        var i = 0
        while (i < count) {
            val v = pcm[i].toInt()
            sum += if (v < 0) -v else v
            samples++
            i += 4
        }
        if (samples == 0) return -1
        val mean = sum / samples
        val vol = (volume.coerceIn(0f, 1f) * 256f).toInt()
        return (mean * vol * MeViomiLed.HALF_COUNT / (LED_FULL_MEAN * 256))
            .coerceIn(0, MeViomiLed.HALF_COUNT)
    }

    /** 按音频帧位置排队的灯效；队列项编码为 (帧位置 shl 8) or 颗数 */
    private fun postLed(lit: Int, framePos: Long) {
        synchronized(ledLock) {
            if (!playing || lit == ledPosted) return
            ledPosted = lit
            ledQueue.addLast((framePos shl 8) or lit.toLong())
            ledLock.notifyAll()
        }
    }

    /** 熄灭响度灯：清掉未生效的灯效，并让灯立刻熄灭 */
    private fun stopLed() {
        if (!ledOn) return
        synchronized(ledLock) {
            if (ledPosted == 0 && ledQueue.isEmpty()) return
            ledPosted = 0
            ledQueue.clear()
            ledQueue.addLast(0L)
            ledLock.notifyAll()
        }
    }

    /**
     * 专门的写灯线程：等播放头走到对应帧之后才写 sysfs，
     * 这样灯环跟实际听到的声音同步，而不是跟提前解码/缓冲的 PCM 同步。
     */
    private fun startLedThread() {
        val t = Thread({
            var written = -1
            try {
                while (!released) {
                    var target = -1
                    synchronized(ledLock) {
                        val track = audioTrack
                        val head = if (track != null) {
                            try {
                                track.playbackHeadPosition
                            } catch (_: Exception) {
                                0
                            }
                        } else {
                            0
                        }
                        val played = (head - playedBaseFrames).toLong()
                        while (ledQueue.isNotEmpty() && (ledQueue.first() ushr 8) <= played) {
                            target = (ledQueue.removeFirst() and 0xFF).toInt()
                        }
                        if (target < 0) ledLock.wait(8)
                    }
                    if (target >= 0 && target != written) {
                        written = target
                        MeViomiLed.setBothEnds(target, LED_R, LED_G, LED_B)
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "me-led")
        t.isDaemon = true
        t.start()
        ledThread = t
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private companion object {
        const val LED_R = 81
        const val LED_G = 167
        const val LED_B = 249

        /** 平均振幅 × 音量 达到这个值（约满幅 25%）时两侧 6 颗全亮 */
        const val LED_FULL_MEAN = 8192
    }
}
