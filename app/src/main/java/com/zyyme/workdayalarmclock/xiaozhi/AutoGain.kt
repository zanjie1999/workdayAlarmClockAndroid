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
 * - 升快降慢，每帧只挪一小步、帧内线性过渡，听不出台阶也不会泵动；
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

    /** 第一次收敛前直接跳到目标值：会话开头第一句不该被 400ms 的爬坡闷掉半截 */
    private var converged = false

    /** 原地处理一段 16bit PCM */
    fun process(samples: ShortArray, length: Int) {
        if (length <= 0) return
        updateGain(levelOf(samples, length))
        applyGain(samples, length)
    }

    /** 一段的 RMS 折算成 dBFS */
    private fun levelOf(samples: ShortArray, length: Int): Float {
        var sum = 0.0
        for (i in 0 until length) {
            val v = samples[i] / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / length)
        if (rms < 1e-6) return SILENCE_DB
        return (20.0 * log10(rms)).toFloat()
    }

    private fun updateGain(levelDb: Float) {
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
        if (levelDb <= noiseFloorDb + SPEECH_MARGIN_DB) return
        val target = (TARGET_DB - levelDb).coerceIn(0f, MAX_GAIN_DB)
        gainDb = when {
            !converged -> target.also { converged = true }
            target > gainDb -> minOf(target, gainDb + ATTACK_STEP_DB)
            else -> maxOf(target, gainDb - RELEASE_STEP_DB)
        }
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
        // 帧内线性过渡，避免每帧一个台阶
        val step = (to - from) / length
        var gain = from
        for (i in 0 until length) {
            gain += step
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

        /** 每个 20ms 帧最多升多少 dB */
        private const val ATTACK_STEP_DB = 1.5f

        /** 每个 20ms 帧最多降多少 dB（降得慢，句间停顿不把增益抽回去） */
        private const val RELEASE_STEP_DB = 0.25f

        /** 噪声底每帧最多爬多少 dB（20ms 一帧 → 约 1dB/s） */
        private const val NOISE_RISE_DB = 0.02f

        /** 高于噪声底多少 dB 才算有人在说话 */
        private const val SPEECH_MARGIN_DB = 6f

        /** 软限幅拐点，约 -1.4dBFS */
        private const val SOFT_KNEE = 0.85f

        private const val SILENCE_DB = -120f
    }
}
