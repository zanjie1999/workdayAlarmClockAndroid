package com.zyyme.workdayalarmclock.voicewake

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.zyyme.workdayalarmclock.wake.AudioDenoiseHost
import com.zyyme.workdayalarmclock.wake.WakeWordHost
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 语音唤醒引擎。由宿主用 DexClassLoader 加载并强转成 [WakeWordHost]。
 *
 * 线程模型跟宿主的采集保持一致：
 * - [acceptPcm] 跑在宿主的采集线程上，只做 short->float 转换 + 非阻塞入队，
 *   绝不能在这里跑推理（会把 AudioRecord 拖到溢出丢帧）；
 * - "voicewake-kws" 线程从队列取数据喂给 KeywordSpotter。
 *
 * 另外还实现了 [AudioDenoiseHost]：上行降噪（GTCRN）也放在这个插件里，
 * 因为 so 和模型只在这份 APK 里。宿主会为降噪单独 new 一个实例，
 * 和唤醒那个实例各用各的，互不干扰——[release] 唤醒这边不会把降噪会话带走。
 */
class WakeWordEngine : WakeWordHost, AudioDenoiseHost {

    private val queue = ArrayBlockingQueue<FloatArray>(QUEUE_CAPACITY)

    @Volatile
    private var running = false

    private var worker: Thread? = null
    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null

    // ---- 上行降噪。和唤醒那套完全独立：宿主 new 另一个实例，只调下面三个方法 ----
    private var denoiser: OnlineSpeechDenoiser? = null

    /** 已增强、还没被取走的样本环形缓冲 */
    private var denoiseFifo = FloatArray(0)
    private var denoiseHead = 0
    private var denoiseSize = 0

    @Volatile
    private var listener: WakeWordHost.Listener? = null

    override fun init(
        assets: AssetManager,
        keywords: String,
        threshold: Float,
        listener: WakeWordHost.Listener?
    ) {
        this.listener = listener
        // 同一实例可能被重复 init：先把采集线程停掉再放旧的原生对象，
        // 否则 worker 手里还攥着已释放的指针，native 层直接崩
        stop()
        releaseModel()
        try {
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$ASSET_DIR/encoder.int8.onnx",
                        decoder = "$ASSET_DIR/decoder.int8.onnx",
                        joiner = "$ASSET_DIR/joiner.int8.onnx"
                    ),
                    tokens = "$ASSET_DIR/tokens.txt",
                    numThreads = 2,
                    modelType = "zipformer2"
                ),
                keywordsFile = "$ASSET_DIR/keywords.txt",
                keywordsScore = 1.0f,
                keywordsThreshold = threshold
            )
            val created = KeywordSpotter(assetManager = assets, config = config)
            spotter = created
            stream = created.createStream(keywords)
        } catch (e: Throwable) {
            this.listener?.onError("唤醒模型加载失败：${e.message}")
        }
    }

    override fun start() {
        if (running) return
        if (spotter == null || stream == null) return
        running = true
        queue.clear()
        worker = Thread({ loop() }, "voicewake-kws").apply { start() }
    }

    override fun stop() {
        running = false
        val current = worker
        worker = null
        current?.interrupt()
        if (current != null && current !== Thread.currentThread()) {
            try {
                current.join(300)
            } catch (ignored: InterruptedException) {
            }
        }
        queue.clear()
    }

    override fun release() {
        stop()
        releaseModel()
    }

    /** 只释放原生对象，不动线程（[init] 重建引擎和 [release] 都会用到） */
    private fun releaseModel() {
        try {
            stream?.release()
        } catch (ignored: Throwable) {
        }
        stream = null
        try {
            spotter?.release()
        } catch (ignored: Throwable) {
        }
        spotter = null
    }

    // ---------------------------------------------------------------- 上行降噪

    /**
     * 加载 GTCRN 并预热。宿主在会话开始前调一次，之后每 20ms 一段调用 [processDenoise]。
     *
     * 模型选 GTCRN 而不是 DPDFNet：这台机器是 Cortex-A7，GTCRN 每秒 33 MMACs，
     * DPDFNet 最便宜的 baseline 也有 360 MMACs，差一个数量级，跑不动。
     */
    @Synchronized
    override fun prepareDenoise(assets: AssetManager): Boolean {
        if (denoiser != null) return true
        return try {
            val config = OnlineSpeechDenoiserConfig(
                model = OfflineSpeechDenoiserModelConfig(
                    gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = DENOISE_MODEL),
                    numThreads = 1
                )
            )
            val created = OnlineSpeechDenoiser(assetManager = assets, config = config)
            val shift = created.frameShiftInSamples
            if (shift <= 0) {
                created.release()
                return false
            }
            denoiser = created
            // 固定延迟对齐：先垫 shift 个静音，之后每帧"进多少出多少"，
            // 输出长度就恒等于输入长度，宿主不用关心模型内部攒了几帧
            denoiseFifo = FloatArray(maxOf(shift * 2, 1024))
            denoiseHead = 0
            denoiseSize = 0
            pushDenoiseFifo(FloatArray(shift))
            true
        } catch (e: Throwable) {
            releaseDenoise()
            false
        }
    }

    @Synchronized
    override fun processDenoise(input: ShortArray, output: ShortArray, length: Int) {
        val engine = denoiser ?: throw IllegalStateException("降噪器未初始化")
        if (length <= 0) return
        // 模型吃 [-1,1] 浮点，且要求数组长度就是样本数，不能多给
        val floats = FloatArray(length)
        for (i in 0 until length) {
            floats[i] = input[i] / 32768.0f
        }
        pushDenoiseFifo(engine.run(floats, SAMPLE_RATE).samples)
        var i = 0
        while (i < length && denoiseSize > 0) {
            val v = denoiseFifo[denoiseHead] * 32768.0f
            output[i] = when {
                v >= 32767f -> Short.MAX_VALUE
                v <= -32768f -> Short.MIN_VALUE
                else -> v.roundToInt().toShort()
            }
            denoiseHead++
            if (denoiseHead == denoiseFifo.size) denoiseHead = 0
            denoiseSize--
            i++
        }
        // 模型偶尔吐得比输入少（起步/收尾），差的那几帧补静音，保持等长
        while (i < length) {
            output[i] = 0
            i++
        }
    }

    @Synchronized
    override fun releaseDenoise() {
        try {
            denoiser?.release()
        } catch (ignored: Throwable) {
        }
        denoiser = null
        denoiseFifo = FloatArray(0)
        denoiseHead = 0
        denoiseSize = 0
    }

    /** 环形缓冲，容量不够就线性化后翻倍（正常不会触发，只有补发预滚那种大块才会） */
    private fun pushDenoiseFifo(samples: FloatArray) {
        if (samples.isEmpty()) return
        val need = denoiseSize + samples.size
        if (need > denoiseFifo.size) {
            var capacity = maxOf(denoiseFifo.size, 1024)
            while (capacity < need) capacity *= 2
            val grown = FloatArray(capacity)
            var idx = denoiseHead
            for (i in 0 until denoiseSize) {
                grown[i] = denoiseFifo[idx]
                idx++
                if (idx == denoiseFifo.size) idx = 0
            }
            denoiseFifo = grown
            denoiseHead = 0
        }
        var idx = denoiseHead + denoiseSize
        if (idx >= denoiseFifo.size) idx -= denoiseFifo.size
        for (v in samples) {
            denoiseFifo[idx] = v
            idx++
            if (idx == denoiseFifo.size) idx = 0
        }
        denoiseSize = need
    }

    // ---------------------------------------------------------------- 唤醒

    override fun acceptPcm(samples: ShortArray, length: Int) {
        if (!running || length <= 0) return
        // 宿主会复用这个数组，必须拷出来
        val floats = FloatArray(length)
        for (i in 0 until length) {
            floats[i] = samples[i] / 32768.0f
        }
        if (!queue.offer(floats)) {
            queue.poll()
            queue.offer(floats)
        }
    }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        val spotter = this.spotter ?: return
        val stream = this.stream ?: return
        while (running) {
            val chunk = try {
                queue.poll(100L, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            if (!running) break
            try {
                stream.acceptWaveform(chunk, SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    val result = spotter.getResult(stream)
                    if (result.keyword.isNotEmpty()) {
                        listener?.onWake(result.keyword)
                        spotter.reset(stream)
                        break
                    }
                }
            } catch (e: Throwable) {
                listener?.onError("唤醒检测出错：${e.message}")
                break
            }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FEATURE_DIM = 80
        private const val ASSET_DIR = "kws"

        /** 降噪模型，放在插件 assets 根目录（build.gradle 里 noCompress "onnx"） */
        private const val DENOISE_MODEL = "gtcrn_simple.onnx"

        private const val QUEUE_CAPACITY = 64
    }
}
