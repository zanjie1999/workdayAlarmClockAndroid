package com.zyyme.workdayalarmclock

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Go 端 player/eq.go 的 Kotlin 移植，挂在播放器实例下使用，不是全局单例。
 * 只负责 DSP：系数计算、虚拟低音、逐采样处理，PCM 由 MePlayer 解码后交进来。
 */
class PlayerEq(initialSettings: Settings) {

    private var settings: Settings = initialSettings

    data class Band(val type: String, val freq: Double, val gain: Double, val q: Double)

    data class Settings(
        val enabled: Boolean,
        val bands: List<Band>,
        val preamp: Double,
        val virtualBass: Double,
        val virtualBassFreq: Double
    ) {
        /** 和 Go 的 rebuildLocked 一致：全 0dB 且无虚拟低音等价于关闭 */
        val active: Boolean
            get() = enabled && (preamp != 0.0 || virtualBass > 0.0 || bands.any { bandActive(it) })

        companion object {
            /** 未收到配置或解析失败时使用的关闭状态 */
            val OFF = Settings(false, emptyList(), 0.0, 0.0, 0.0)

            fun parse(json: String): Settings? {
                return try {
                    val o = JSONObject(json)
                    val arr = o.optJSONArray("bands")
                    val bands = ArrayList<Band>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val b = arr.optJSONObject(i) ?: continue
                            bands.add(
                                Band(
                                    b.optString("type"),
                                    num(b, "freq", 0.0),
                                    num(b, "gain", 0.0),
                                    num(b, "q", 0.0)
                                )
                            )
                        }
                    }
                    Settings(
                        o.optBoolean("enabled", false),
                        bands,
                        num(o, "preamp", 0.0),
                        num(o, "virtualBass", 0.0),
                        num(o, "virtualBassFreq", 0.0)
                    )
                } catch (e: Exception) {
                    null
                }
            }

            private fun num(o: JSONObject, key: String, def: Double): Double {
                val v = o.optDouble(key, def)
                return if (v.isNaN() || v.isInfinite()) def else v
            }
        }
    }

    private val state = ArrayList<BiquadState>()
    private var bassState = VirtualBassState()
    private var params: Params? = null
    private var rate = 48000.0

    init {
        rebuild()
    }

    /** 播放中热更新：只重算系数，延迟线状态按频段下标保留 */
    fun applySettings(newSettings: Settings) {
        settings = newSettings
        rebuild()
    }

    fun setSampleRate(sampleRate: Double) {
        if (sampleRate <= 0 || sampleRate == rate) return
        rate = sampleRate
        rebuild()
    }

    /** 切歌或 seek 时清空延迟线，避免拖尾 */
    fun reset() {
        for (s in state) s.clear()
        bassState = VirtualBassState()
    }

    private fun rebuild() {
        val s = settings
        if (!s.enabled) {
            params = null
            return
        }
        val filters = ArrayList<Filter>()
        for ((bi, band) in s.bands.withIndex()) {
            if (!bandActive(band)) continue
            val b = Biquad()
            b.setCoeffs(band, rate)
            filters.add(Filter(b, bi))
        }
        val preamp = 10.0.pow(s.preamp / 20.0)
        var bass: VirtualBass? = null
        var amount = s.virtualBass / 100.0
        if (amount > 0) {
            if (amount > 1.0) amount = 1.0
            amount *= VB_MAX_SCALE
            val freq = if (s.virtualBassFreq <= 0) VB_DEFAULT_FREQ else s.virtualBassFreq
            bass = VirtualBass(amount * VB_OUT_GAIN, min(amount * VB_SUB_PER_AMOUNT, VB_MAX_SUB))
            bass.setCoeffs(freq, rate)
        }
        ensureState(s.bands.size)
        if (filters.isEmpty() && preamp == 1.0 && bass == null) {
            params = null
            return
        }
        params = Params(preamp, filters, bass)
    }

    private fun ensureState(n: Int) {
        if (state.size == n) return
        val old = ArrayList(state)
        state.clear()
        for (i in 0 until n) {
            state.add(if (i < old.size) old[i] else BiquadState())
        }
    }

    /**
     * 原地处理交错 16bit PCM。channels 为 1 或 2。
     * 逻辑与 Go Process 一致：preamp -> 虚拟低音 -> 各非 0dB 频段 -> softLimit。
     */
    fun process(samples: ShortArray, frames: Int, channels: Int) {
        val p = params ?: return
        if (channels != 1 && channels != 2) return
        val preamp = p.preamp
        val bass = p.bass
        val filters = p.filters
        val filterCount = filters.size
        val channelCount = channels
        for (f in 0 until frames) {
            val i = f * channelCount
            var l = samples[i].toDouble()
            var r = if (channels == 2) samples[i + 1].toDouble() else l
            if (preamp != 1.0) {
                l *= preamp
                r *= preamp
            }
            if (bass != null) {
                bass.process(bassState, l, r)
                l = bass.resL
                r = bass.resR
            }
            var fi = 0
            while (fi < filterCount) {
                val filter = filters[fi]
                val st = state[filter.band]
                l = filter.coeffs.process(st, l, 0)
                r = filter.coeffs.process(st, r, 1)
                fi++
            }
            if (bass != null) {
                l = softLimit(l)
                r = softLimit(r)
            }
            samples[i] = clampS16(l)
            if (channels == 2) samples[i + 1] = clampS16(r)
        }
    }

    private class Filter(val coeffs: Biquad, val band: Int)

    private class Params(val preamp: Double, val filters: List<Filter>, val bass: VirtualBass?)

    private class BiquadState {
        val x1 = DoubleArray(2)
        val x2 = DoubleArray(2)
        val y1 = DoubleArray(2)
        val y2 = DoubleArray(2)

        fun clear() {
            java.util.Arrays.fill(x1, 0.0)
            java.util.Arrays.fill(x2, 0.0)
            java.util.Arrays.fill(y1, 0.0)
            java.util.Arrays.fill(y2, 0.0)
        }
    }

    private class Biquad {
        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a1 = 0.0
        var a2 = 0.0

        fun setBypass() {
            b0 = 1.0
            b1 = 0.0
            b2 = 0.0
            a1 = 0.0
            a2 = 0.0
        }

        fun setCoeffs(band: Band, sampleRate: Double) {
            if (sampleRate <= 0) {
                setBypass()
                return
            }
            val freq = band.freq
            if (freq <= 0 || freq >= sampleRate / 2) {
                setBypass()
                return
            }
            var q = band.q
            if (q <= 0) q = 0.707
            val w0 = 2 * PI * freq / sampleRate
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val a = 10.0.pow(band.gain / 40.0)

            var nb0: Double
            var nb1: Double
            var nb2: Double
            var a0: Double
            var na1: Double
            var na2: Double
            when (band.type) {
                "lowshelf" -> {
                    val alpha = sinW0 / 2 * sqrt((a + 1 / a) * (1 / q - 1) + 2)
                    val sq = 2 * sqrt(a) * alpha
                    nb0 = a * ((a + 1) - (a - 1) * cosW0 + sq)
                    nb1 = 2 * a * ((a - 1) - (a + 1) * cosW0)
                    nb2 = a * ((a + 1) - (a - 1) * cosW0 - sq)
                    a0 = (a + 1) + (a - 1) * cosW0 + sq
                    na1 = -2 * ((a - 1) + (a + 1) * cosW0)
                    na2 = (a + 1) + (a - 1) * cosW0 - sq
                }
                "highshelf" -> {
                    val alpha = sinW0 / 2 * sqrt((a + 1 / a) * (1 / q - 1) + 2)
                    val sq = 2 * sqrt(a) * alpha
                    nb0 = a * ((a + 1) + (a - 1) * cosW0 + sq)
                    nb1 = -2 * a * ((a - 1) + (a + 1) * cosW0)
                    nb2 = a * ((a + 1) + (a - 1) * cosW0 - sq)
                    a0 = (a + 1) - (a - 1) * cosW0 + sq
                    na1 = 2 * ((a - 1) - (a + 1) * cosW0)
                    na2 = (a + 1) - (a - 1) * cosW0 - sq
                }
                "peaking" -> {
                    val alpha = sinW0 / (2 * q)
                    nb0 = 1 + alpha * a
                    nb1 = -2 * cosW0
                    nb2 = 1 - alpha * a
                    a0 = 1 + alpha / a
                    na1 = -2 * cosW0
                    na2 = 1 - alpha / a
                }
                "lowpass" -> {
                    val alpha = sinW0 / (2 * q)
                    nb0 = (1 - cosW0) / 2
                    nb1 = 1 - cosW0
                    nb2 = nb0
                    a0 = 1 + alpha
                    na1 = -2 * cosW0
                    na2 = 1 - alpha
                }
                "highpass" -> {
                    val alpha = sinW0 / (2 * q)
                    nb0 = (1 + cosW0) / 2
                    nb1 = -(1 + cosW0)
                    nb2 = nb0
                    a0 = 1 + alpha
                    na1 = -2 * cosW0
                    na2 = 1 - alpha
                }
                else -> {
                    setBypass()
                    return
                }
            }
            if (a0 == 0.0 || a0.isNaN()) {
                setBypass()
                return
            }
            b0 = nb0 / a0
            b1 = nb1 / a0
            b2 = nb2 / a0
            a1 = na1 / a0
            a2 = na2 / a0
        }

        fun process(s: BiquadState, x: Double, ch: Int): Double {
            val y = b0 * x + b1 * s.x1[ch] + b2 * s.x2[ch] - a1 * s.y1[ch] - a2 * s.y2[ch]
            s.x2[ch] = s.x1[ch]
            s.x1[ch] = x
            s.y2[ch] = s.y1[ch]
            s.y1[ch] = y
            return y
        }
    }

    private class VirtualBassState {
        val lp = BiquadState()
        val lp2 = BiquadState()
        val hp = BiquadState()
        val hp2 = BiquadState()
        val post = BiquadState()
        var dcX = 0.0
        var dcY = 0.0
        var env = 0.0
    }

    private class VirtualBass(private val out: Double, private val sub: Double) {
        private val lp = Biquad()
        private val lp2 = Biquad()
        private val hp = Biquad()
        private val hp2 = Biquad()
        private val post = Biquad()
        private var dcR = 0.0
        private var rel = 0.0
        var resL = 0.0
        var resR = 0.0

        fun setCoeffs(cutoff: Double, sampleRate: Double) {
            val lpBand = Band("lowpass", cutoff, 0.0, 0.707)
            lp.setCoeffs(lpBand, sampleRate)
            lp2.setCoeffs(lpBand, sampleRate)
            val hpBand = Band("highpass", max(cutoff, 90.0), 0.0, 0.707)
            hp.setCoeffs(hpBand, sampleRate)
            hp2.setCoeffs(hpBand, sampleRate)
            val postBand = Band("lowpass", max(cutoff * 4.5, 500.0), 0.0, 0.707)
            post.setCoeffs(postBand, sampleRate)
            if (sampleRate > 0) {
                dcR = exp(-2 * PI * 20 / sampleRate)
                rel = exp(-1 / (0.08 * sampleRate))
            }
        }

        fun process(s: VirtualBassState, lIn: Double, rIn: Double) {
            var l = lIn
            var r = rIn
            val x = (l + r) * 0.5
            val y = x - s.dcX + dcR * s.dcY
            s.dcX = x
            s.dcY = y
            var m = lp.process(s.lp, y, 0)
            m = lp2.process(s.lp2, m, 0)

            val a = abs(m)
            var env = s.env * rel
            if (a > env) env = a
            s.env = env

            val subVal = sub * m
            l -= subVal
            r -= subVal

            if (env <= VB_GATE) {
                var h = hp.process(s.hp, 0.0, 0)
                h = hp2.process(s.hp2, h, 0)
                h = post.process(s.post, h, 0) * out
                resL = l + h
                resR = r + h
                return
            }

            var u = m / env
            u = u * (1 + VB_DRIVE) / (1 + VB_DRIVE * abs(u))
            val u2 = u * u
            val t2 = 2 * u2 - 1
            val t3 = u * (4 * u2 - 3)
            val t4 = 2 * u * t3 - t2
            var h = (VB_W2 * t2 + VB_W3 * t3 + VB_W4 * t4) * VB_WNORM

            var gate = (env - VB_GATE) * (1 / (VB_GATE * 3))
            if (gate > 1) gate = 1.0
            val lvl = env * (2 * VB_REF) / (env + VB_REF)
            h *= lvl * gate

            h = hp.process(s.hp, h, 0)
            h = hp2.process(s.hp2, h, 0)
            h = post.process(s.post, h, 0) * out
            resL = l + h
            resR = r + h
        }
    }

    private fun softLimit(v: Double): Double {
        if (v > VB_KNEE) {
            val d = v - VB_KNEE
            return VB_KNEE + d / (1 + d / (32767 - VB_KNEE))
        }
        if (v < -VB_KNEE) {
            val d = -v - VB_KNEE
            return -VB_KNEE - d / (1 + d / (32767 - VB_KNEE))
        }
        return v
    }

    private fun clampS16(v: Double): Short {
        if (v > 32767.0) return 32767
        if (v < -32768.0) return -32768
        val r = if (v >= 0) floor(v + 0.5) else ceil(v - 0.5)
        return r.toInt().toShort()
    }
}

private fun bandActive(band: PlayerEq.Band): Boolean = band.gain != 0.0 && band.freq > 0.0

private const val VB_DEFAULT_FREQ = 100.0
private const val VB_GATE = 96.0
private const val VB_REF = 6000.0
private const val VB_OUT_GAIN = 4.0
private const val VB_MAX_SCALE = 2.5
private const val VB_SUB_PER_AMOUNT = 0.4
private const val VB_MAX_SUB = 0.8
private const val VB_DRIVE = 1.5
private const val VB_W2 = 1.0
private const val VB_W3 = 0.6
private const val VB_W4 = 0.3
private const val VB_WNORM = 1.0 / (VB_W2 + VB_W3 + VB_W4)
private const val VB_KNEE = 26000.0
