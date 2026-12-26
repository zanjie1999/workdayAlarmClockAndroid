package com.zyyme.workdayalarmclock.xiaozhi

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 上行响度均衡（自动增益）。
 *
 * 裸麦在多数设备的 HAL 上不给增益，16bit 下有效位没几个，电平能低到 -40dBFS；
 * 而开了「麦克风降噪」走通话链路时又被 HAL 的 AGC 顶到接近满刻度。同一台机器两条链路
 * 能差 30dB，服务端的识别率也跟着抖。这里按**说话段的响度**做慢速补偿，把电平拉到统一目标。
 *
 * 几个刻意的取舍：
 * - 只在判为语音的帧更新增益：安静时不动，噪声不会把增益一路拉来拉去（普通峰值 AGC 的通病）；
 * - 噪声底用「掉下去立刻跟、往上爬极慢」的最小值跟踪，空调/风扇这种稳态噪声会被认成底噪，
 *   而不是被当成语音；
 * - 升慢降快：需要更多增益时每帧只挪一小步（护住安静段的底噪），需要更少增益时立刻让路——
 * - **每帧按峰值反推增益上限**：`峰值 + 增益 <= [PEAK_CEILING_DB]`，超了当场钳下来、不等爬坡。
 * - **放大后的噪声底也封顶**：`噪声底 + 增益 <= [NOISE_CEILING_DB]`，安静段底噪不会被同一份
 *   人声增益一起顶到人声那么响；数字静音帧（采集启动/降噪垫的 0）不参与噪声底跟踪，
 *   否则噪声底会瞬间掉到 -120dB，后面的正常底噪全被误判成语音、增益直接顶满。
 * - 只提不降（增益 >= 0dB），压峰值交给末端软限幅——硬削在 Opus 里会变成刺耳的爆音。
 *
 * 成本：每 20ms 帧一次 sqrt/log，每样本一次乘加，A7 上可以忽略。
 *
 * 状态**不要**跨「说话打断」的编码管线挂/摘重建，否则每次挂回来增益都会跳一下。
 * 本类只在编码线程上使用，不需要线程安全。
 */
class AutoGain {

    /** 当前目标增益（dB），只会 >= 0 */
    private var gainDb = 0f

    /** 上一帧实际用出去的增益（dB），用来做帧内过渡 */
    private var appliedDb = 0f

    private var noiseFloorDb = 0f
    private var started = false

    /** 本帧峰值（dBFS，取绝对值最大），[levelOf] 顺手算出来给峰值钳制用 */
    private var framePeakDb = SILENCE_DB

    /** 第一次收敛前直接跳到目标值：会话开头第一句不该被 400ms 的爬坡闷掉半截 */
    private var converged = false

    /** 原地处理一段 16bit PCM */
    fun process(samples: ShortArray, length: Int) {
        if (length <= 0) return
        updateGain(levelOf(samples, length))
        applyGain(samples, length)
    }

    /** 一段的 RMS 折算成 dBFS，同时把峰值留在 [framePeakDb] */
    private fun levelOf(samples: ShortArray, length: Int): Float {
        var sum = 0.0
        var peak = 0
        for (i in 0 until length) {
            val raw = samples[i].toInt()
            val abs = if (raw < 0) -raw else raw
            if (abs > peak) peak = abs
            val v = raw / 32768.0
            sum += v * v
        }
        framePeakDb = if (peak < 1) SILENCE_DB else (20.0 * log10(peak / 32768.0)).toFloat()
        val rms = sqrt(sum / length)
        if (rms < 1e-6) return SILENCE_DB
        return (20.0 * log10(rms)).toFloat()
    }

    private fun updateGain(levelDb: Float) {
        // 数字静音（采集刚启动、降噪模型预热垫的零）不能用来当噪声底：
        // 否则噪声底会瞬间掉到 -120dB，之后的正常底噪全被当成语音，增益直接顶满
        if (levelDb > NOISE_TRACK_GATE_DB) {
            // 噪声底：变低立刻跟上，变高每帧最多爬一点。
            // 这样「一直有声音」不会把底噪慢慢顶到人声的位置，句间一停顿又把底噪拉回真实值。
            if (!started) {
                noiseFloorDb = levelDb
                started = true
            } else if (levelDb < noiseFloorDb) {
                noiseFloorDb = levelDb
            } else {
                noiseFloorDb = minOf(levelDb, noiseFloorDb + NOISE_RISE_DB)
            }
            // 只有明显高于噪声底才当人在说话，安静段的电平不参与增益计算
            if (levelDb > noiseFloorDb + SPEECH_MARGIN_DB) {
                val target = (TARGET_DB - levelDb).coerceIn(0f, MAX_GAIN_DB)
                gainDb = when {
                    !converged -> target.also { converged = true }
                    target > gainDb -> minOf(target, gainDb + RISE_STEP_DB)
                    else -> maxOf(target, gainDb - FALL_STEP_DB)
                }
            }
            // 噪声底天花板：放大后的底噪不许越过 NOISE_CEILING_DB，
            // 配合人声目标 TARGET_DB，安静段底噪至少比人声低 18dB
            val byNoise = (NOISE_CEILING_DB - noiseFloorDb).coerceIn(0f, MAX_GAIN_DB)
            if (byNoise < gainDb) gainDb = byNoise
        }
        // 峰值钳制：不管这一帧被判成语音还是音乐，乘上增益之后的峰值都不许越过天花板。
        // 放在爬坡之后、应用之前，所以是「当场」生效，最多影响当前帧的 20ms 过渡。
        val byPeak = (PEAK_CEILING_DB - framePeakDb).coerceIn(0f, MAX_GAIN_DB)
        if (byPeak < gainDb) gainDb = byPeak
    }

    private fun applyGain(samples: ShortArray, length: Int) {
        val from = 10f.pow(appliedDb / 20f)
        val to = 10f.pow(gainDb / 20f)
        appliedDb = gainDb
        if (from == to) {
            if (from == 1f) return
            for (i in 0 until length) {
                samples[i] = toShort(samples[i] / 32768f * from)
            }
            return
        }
        // 帧内过渡，避免每帧一个台阶。
        // 降增益是「快攻」：5ms 就压到位，剩下大半个帧已经是新增益——峰值钳制只可能伤到开头这几毫秒。
        // 升增益还是铺满整帧，爬坡本来就慢，铺开更不容易听出台阶。
        val rampSamples = if (to < from) (length / 4).coerceAtLeast(1) else length
        val step = (to - from) / rampSamples
        var gain = from
        for (i in 0 until length) {
            if (i < rampSamples) gain += step
            samples[i] = toShort(samples[i] / 32768f * gain)
        }
    }

    private fun toShort(value: Float): Short {
        val limited = softLimit(value) * 32767f
        return when {
            limited >= 32767f -> Short.MAX_VALUE
            limited <= -32768f -> Short.MIN_VALUE
            else -> limited.roundToInt().toShort()
        }
    }

    /** 拐点以上用 tanh 压过去，既不会硬削也不会无限制地顶 [0,1] */
    private fun softLimit(value: Float): Float {
        val magnitude = if (value < 0f) -value else value
        if (magnitude <= SOFT_KNEE) return value
        val over = (magnitude - SOFT_KNEE) / (1f - SOFT_KNEE)
        val shaped = SOFT_KNEE + (1f - SOFT_KNEE) * tanh(over)
        return if (value < 0f) -shaped else shaped
    }

    companion object {
        /** 语音段的目标电平（dBFS）。ASR 端 -20~-26 都吃得下，这里留点余量 */
        private const val TARGET_DB = -22f

        /** 最大提升。裸麦可能只有 -40dBFS，得留够 */
        private const val MAX_GAIN_DB = 30f

        /** 每个 20ms 帧最多升多少 dB（75dB/s）。升慢一点，安静段的底噪不会被一波一波泵起来 */
        private const val RISE_STEP_DB = 1.5f

        /**
         * 每个 20ms 帧最多降多少 dB（150dB/s）。
         * 这段时间里人声全部带着几十 dB 的增益进软限幅，就是那个「爆」。
         */
        private const val FALL_STEP_DB = 3f

        /**
         * 输出峰值的上限（dBFS）。每帧用「天花板 - 本帧峰值」反推最大可用增益，
         * 超过就当场钳住。留 3dB 余量给帧内过渡和 Opus 的编码过冲。
         */
        private const val PEAK_CEILING_DB = -3f

        /** 放大后的噪声底上限（dBFS RMS）。配合 TARGET_DB=-22，保证安静段底噪至少比人声低 18dB */
        private const val NOISE_CEILING_DB = -40f

        /** 低于这个电平（dBFS RMS）的帧当作数字静音，不参与噪声底跟踪和语音判定 */
        private const val NOISE_TRACK_GATE_DB = -90f

        /** 噪声底每帧最多爬多少 dB（20ms 一帧 → 约 1dB/s） */
        private const val NOISE_RISE_DB = 0.02f

        /** 高于噪声底多少 dB 才算有人在说话 */
        private const val SPEECH_MARGIN_DB = 6f

        /** 软限幅拐点，约 -1.4dBFS */
        private const val SOFT_KNEE = 0.85f

        private const val SILENCE_DB = -120f
    }
}
