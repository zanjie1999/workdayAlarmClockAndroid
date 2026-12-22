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
 */
class WomicAudioCapture(
    /** 采集采样率：48000；叮咚Play 只能 16000 */
    private val sampleRate: Int = 48000,
    /** 降噪开关：开走通话音源 VOICE_COMMUNICATION（配合外面的 MODE_IN_COMMUNICATION），关走裸麦 MIC */
    private val denoise: Boolean,
    /** 自动增益：按 20ms 帧做上行响度均衡 */
    private val autoGain: Boolean,
    /** AI 降噪：走唤醒插件里的 GTCRN（只支持 16k），插件不可用时自动退回原始音频 */
    private val aiDenoise: Boolean = false,
    private val onPcm: (ShortArray, Int) -> Unit,
    private val onError: (String) -> Unit = {},
    private val log: (String) -> Unit = {}
) {

    companion object {
        private const val BYTES_PER_SAMPLE = 2

        /** 采集缓冲时长，和小智采集保持一致 */
        private const val CAPTURE_BUFFER_MS = 200
    }

    /** 每次 read 20ms，切帧/发送线程按 20ms 节拍处理 */
    private val readSamples = sampleRate / 50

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
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            running.set(false)
            onError("${sampleRate / 1000}k 麦克风不可用（缓冲区参数不被支持）")
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, sampleRate * BYTES_PER_SAMPLE * CAPTURE_BUFFER_MS / 1000)
        val source = if (denoise) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val recorder = try {
            @Suppress("DEPRECATION")
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            running.set(false)
            onError("创建 ${sampleRate / 1000}k AudioRecord 失败：${e.message}")
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            running.set(false)
            onError("麦克风被占用（${sampleRate / 1000}k AudioRecord 初始化失败）")
            return false
        }
        record = recorder
        gain = if (autoGain) AutoGain() else null
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            releaseAll()
            running.set(false)
            onError("启动 ${sampleRate / 1000}k 录音失败：${e.message}")
            return false
        }
        recording = true
        log(
            "录音参数 ${sampleRate}Hz 单声道 音源=${if (denoise) "VOICE_COMMUNICATION" else "MIC"}" +
                    " | 自动增益=${if (autoGain) "开" else "关"}" +
                    " | AI降噪=${if (aiDenoise) "开" else "关"}"
        )
        captureThread = Thread({ captureLoop(recorder) }, "womic-capture").apply { start() }
        return true
    }

    private fun captureLoop(recorder: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ShortArray(readSamples)
        try {
            while (running.get()) {
                val read = try {
                    recorder.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    if (running.get()) onError("读取 ${sampleRate / 1000}k 麦克风失败：${e.message}")
                    break
                }
                if (read <= 0) {
                    if (read < 0) {
                        if (running.get()) onError("${sampleRate / 1000}k 麦克风读取错误 code=$read")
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
                onPcm(buffer, read)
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
