package com.zyyme.workdayalarmclock.womic

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import com.zyyme.workdayalarmclock.xiaozhi.AutoGain
import com.zyyme.workdayalarmclock.xiaozhi.wake.VoiceWakeBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WO Mic 兜底采集：单声道 PCM16，每次 read 20ms（48k 时 960 样本，16k 时 320 样本）。
 *
 * 小智自己的采集固定 16k，只能给 WO Mic 8k 带宽；小智没占麦时默认用 48k 开全频带。
 * 叮咚Play（Intelcht_mrd）的麦克风 HAL 只能出 16k，外面会传 sampleRate=16000。
 * 开了 AI 降噪时也用 16k（GTCRN 模型只吃 16k），外面同样传 sampleRate=16000。
 * 音源和自动增益照小智设置里的麦克风配置；AI 降噪走 [VoiceWakeBridge.denoise]，
 * 插件没准备好时自动按原始音频继续。
 * 采集线程只做 read + 降噪 + 增益 + 回调（回调方只拷贝入队），编码在 WO Mic 的发送线程。
 *
 * 请求 48k 时会在启动时实测 AudioRecord 读满一帧的真实耗时，用来识别 HAL 实际只出 16k 的机器：
 * 这种机器把 16k 数据按 48k 编码会变成 3 倍速，检测到后自动按 16k 重建采集，
 * 并通过 [onPcm] 的第三个参数把实际采样率交给编码侧。
 */
class WomicAudioCapture(
    /** 请求采集采样率：48000；叮咚Play 只能 16000 */
    private val sampleRate: Int = 48000,
    /** 降噪开关：开走通话音源 VOICE_COMMUNICATION（配合外面的 MODE_IN_COMMUNICATION），关走裸麦 MIC */
    private val denoise: Boolean,
    /** 自动增益：按 20ms 帧做上行响度均衡 */
    private val autoGain: Boolean,
    /** AI 降噪：走唤醒插件里的 GTCRN（只支持 16k），插件不可用时自动退回原始音频 */
    private val aiDenoise: Boolean = false,
    private val onPcm: (ShortArray, Int, Int) -> Unit,
    private val onError: (String) -> Unit = {},
    private val log: (String) -> Unit = {}
) {

    companion object {
        private const val BYTES_PER_SAMPLE = 2

        /** 采集缓冲时长，和小智采集保持一致 */
        private const val CAPTURE_BUFFER_MS = 200

        /** HAL 实际只出 16k 时降级到的采样率 */
        private const val LOW_RATE = 16000

        /** 实测有效采样率低于此值就认为 HAL 没有按请求的 48k 输出（48k 与 16k 之间留余量） */
        private const val RATE_DETECT_THRESHOLD = 30000

        /** 探测时先丢掉预热帧，再取若干帧中最快的一帧估算有效采样率（调度抖动只会让耗时变长） */
        private const val RATE_DETECT_WARMUP_FRAMES = 1
        private const val RATE_DETECT_SAMPLE_FRAMES = 3
    }

    /** 实际生效的采样率，可能与请求的 [sampleRate] 不同（HAL 只出 16k 时会降级） */
    @Volatile
    private var effectiveSampleRate: Int = sampleRate

    val activeSampleRate: Int get() = effectiveSampleRate

    /** 每次 read 20ms，切帧/发送线程按 20ms 节拍处理 */
    private val readSamples get() = effectiveSampleRate / 50

    private val running = AtomicBoolean(false)

    @Volatile
    private var recording = false

    private var captureThread: Thread? = null
    private var record: AudioRecord? = null
    private var gain: AutoGain? = null
    private var denoiseOut = ShortArray(0)

    val isRecording: Boolean get() = recording

    /** 这个实例是否开了 AI 降噪（外面据此决定别把降噪模型会话释放掉） */
    val isAiDenoise: Boolean get() = aiDenoise

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        var recorder = openRecorder(sampleRate)
        if (recorder == null) {
            running.set(false)
            return false
        }
        var actualRate = sampleRate
        if (sampleRate > LOW_RATE) {
            val measured = detectEffectiveRate(recorder, sampleRate)
            if (measured < RATE_DETECT_THRESHOLD) {
                log("检测到麦克风 HAL 实际只输出约 ${measured}Hz（请求 ${sampleRate}Hz），降级到 ${LOW_RATE / 1000}k 采集")
                try {
                    recorder.stop()
                } catch (ignored: Exception) {
                }
                recorder.release()
                actualRate = LOW_RATE
                recorder = openRecorder(actualRate)
                if (recorder == null) {
                    running.set(false)
                    return false
                }
            }
        }
        effectiveSampleRate = actualRate
        record = recorder
        gain = if (autoGain) AutoGain() else null
        recording = true
        log(
            "录音参数 ${actualRate}Hz 单声道 音源=${if (denoise) "VOICE_COMMUNICATION" else "MIC"}" +
                    " | 自动增益=${if (autoGain) "开" else "关"}" +
                    " | AI降噪=${if (aiDenoise) "开" else "关"}"
        )
        captureThread = Thread({ captureLoop(recorder) }, "womic-capture").apply { start() }
        return true
    }

    /** 按指定采样率创建并启动 AudioRecord；失败时已通过 onError 报告 */
    @SuppressLint("MissingPermission")
    private fun openRecorder(rate: Int): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            onError("${rate / 1000}k 麦克风不可用（缓冲区参数不被支持）")
            return null
        }
        val bufferSize = maxOf(minBuffer * 2, rate * BYTES_PER_SAMPLE * CAPTURE_BUFFER_MS / 1000)
        val source = if (denoise) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val recorder = try {
            @Suppress("DEPRECATION")
            AudioRecord(
                source,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            onError("创建 ${rate / 1000}k AudioRecord 失败：${e.message}")
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onError("麦克风被占用（${rate / 1000}k AudioRecord 初始化失败）")
            return null
        }
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            recorder.release()
            onError("启动 ${rate / 1000}k 录音失败：${e.message}")
            return null
        }
        return recorder
    }

    /**
     * 读满一帧（20ms@请求采样率）需要多久，反推 HAL 实际输出的采样率。
     * 探测读到的样本直接丢弃，不进入正式采集队列；读数异常时按请求采样率返回，不降级。
     */
    private fun detectEffectiveRate(recorder: AudioRecord, rate: Int): Int {
        val probe = ShortArray(rate / 50)
        val oldPriority = Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var fastestRate = 0L
        try {
            for (i in 0 until RATE_DETECT_WARMUP_FRAMES + RATE_DETECT_SAMPLE_FRAMES) {
                val startNs = System.nanoTime()
                val read = recorder.read(probe, 0, probe.size)
                val elapsedNs = System.nanoTime() - startNs
                if (read <= 0 || elapsedNs <= 0L) continue
                val measured = read * 1_000_000_000L / elapsedNs
                if (i >= RATE_DETECT_WARMUP_FRAMES && measured > fastestRate) fastestRate = measured
            }
        } finally {
            Process.setThreadPriority(oldPriority)
        }
        return if (fastestRate == 0L) rate else fastestRate.toInt()
    }

    private fun captureLoop(recorder: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ShortArray(readSamples)
        try {
            while (running.get()) {
                val read = try {
                    recorder.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    if (running.get()) onError("读取 ${effectiveSampleRate / 1000}k 麦克风失败：${e.message}")
                    break
                }
                if (read <= 0) {
                    if (read < 0) {
                        if (running.get()) onError("${effectiveSampleRate / 1000}k 麦克风读取错误 code=$read")
                        break
                    }
                    continue
                }
                // 顺序和小智采集一致：先 AI 降噪再补增益，不然增益把底噪一起顶上去
                if (aiDenoise) {
                    if (denoiseOut.size < read) denoiseOut = ShortArray(read)
                    if (VoiceWakeBridge.denoise(buffer, denoiseOut, read)) {
                        System.arraycopy(denoiseOut, 0, buffer, 0, read)
                    }
                }
                gain?.process(buffer, read)
                onPcm(buffer, read, effectiveSampleRate)
            }
        } finally {
            running.set(false)
            releaseAll()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        recording = false
        try {
            record?.stop()
        } catch (ignored: Exception) {
        }
        // 不 join：采集线程读到返回后自己 release，和 XiaozhiAudioCapture 的停止语义一致
    }

    private fun releaseAll() {
        recording = false
        try {
            record?.release()
        } catch (ignored: Exception) {
        }
        record = null
        gain = null
    }
}
