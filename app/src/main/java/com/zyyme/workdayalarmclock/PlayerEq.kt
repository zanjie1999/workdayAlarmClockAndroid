package com.zyyme.workdayalarmclock

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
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
        val loudness: Boolean,
        val virtualBass: Double,
        val virtualBassFreq: Double
    ) {
        /** 和 Go 的 rebuildLocked 一致：全 0dB 且无虚拟低音、无响度均衡等价于关闭 */
        val active: Boolean
            get() = enabled && (preamp != 0.0 || loudness || virtualBass > 0.0 || bands.any { bandActive(it) })

        companion object {
            /** 未收到配置或解析失败时使用的关闭状态 */
            val OFF = Settings(false, emptyList(), 0.0, false, 0.0, 0.0)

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
                        o.optBoolean("loudness", false),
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

    /** 单个二阶滤波器系数（Double 计算后转 Float 存储） */
    private class Biquad {
        var b0 = 1f
        var b1 = 0f
        var b2 = 0f
        var a1 = 0f
        var a2 = 0f

        fun setCoeffs(band: Band, sampleRate: Double) {
            if (sampleRate <= 0) {
                b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
                return
            }
            val freq = band.freq
            if (freq <= 0 || freq >= sampleRate / 2) {
                b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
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
                    b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
                    return
                }
            }
            if (a0 == 0.0 || a0.isNaN()) {
                b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
                return
            }
            b0 = (nb0 / a0).toFloat()
            b1 = (nb1 / a0).toFloat()
            b2 = (nb2 / a0).toFloat()
            a1 = (na1 / a0).toFloat()
            a2 = (na2 / a0).toFloat()
        }
    }

    private class Filter(val coeffs: Biquad, val band: Int)

    private class FilterState {
        var x1 = 0f
        var x2 = 0f
        var y1 = 0f
        var y2 = 0f

        fun clear() {
            x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f
        }
    }

    private class BassState {
        val lp = FilterState()
        val lp2 = FilterState()
        val hp = FilterState()
        val hp2 = FilterState()
        val post = FilterState()
        var dcX = 0f
        var dcY = 0f
        var env = 0f

        fun clear() {
            lp.clear(); lp2.clear(); hp.clear(); hp2.clear(); post.clear()
            dcX = 0f; dcY = 0f; env = 0f
        }
    }

    private class VirtualBass(val out: Float, val sub: Float) {
        val lp = Biquad()
        val lp2 = Biquad()
        val hp = Biquad()
        val hp2 = Biquad()
        val post = Biquad()
        var dcR = 0f
        var rel = 0f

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
                dcR = exp(-2 * PI * 20 / sampleRate).toFloat()
                rel = exp(-1 / (0.08 * sampleRate)).toFloat()
            }
        }
    }

    private class LoudnessEq {
        val shelfL = Biquad()
        val shelfR = Biquad()
        val hpL = Biquad()
        val hpR = Biquad()
        var blockFrames = 1

        fun setCoeffs(sampleRate: Double) {
            // ITU-R BS.1770 / EBU R128 的 K 加权 pre-filter：38Hz 高通 + 1.7kHz 处 +4dB 高频 shelf
            val shelf = Band("highshelf", 1681.97, 4.0, 0.7071)
            val hp = Band("highpass", 38.135, 0.0, 0.5003)
            shelfL.setCoeffs(shelf, sampleRate)
            shelfR.setCoeffs(shelf, sampleRate)
            hpL.setCoeffs(hp, sampleRate)
            hpR.setCoeffs(hp, sampleRate)
            blockFrames = max(1, Math.round(LOUD_BLOCK_SEC * sampleRate).toInt())
        }
    }

    private class LoudState {
        val shelfL = FilterState()
        val shelfR = FilterState()
        val hpL = FilterState()
        val hpR = FilterState()
        /** 热路径逐采样累加，必须用 Float */
        var blockSum = 0f
        var blockFrames = 0
        val ring = FloatArray(LOUD_BLOCKS)
        var ringIdx = 0
        var filled = 0
        /** 只在每 100ms 块结束时更新，Double 够用且不影响热路径 */
        var gainDb = 0.0
        var gain = 1f
        var step = 0f

        fun clear() {
            shelfL.clear(); shelfR.clear(); hpL.clear(); hpR.clear()
            blockSum = 0f
            blockFrames = 0
            java.util.Arrays.fill(ring, 0f)
            ringIdx = 0
            filled = 0
            gainDb = 0.0
            gain = 1f
            step = 0f
        }
    }

    private var filters: Array<Filter> = emptyArray()
    private var bassState = BassState()
    private var bass: VirtualBass? = null
    private var loudState = LoudState()
    private var loud: LoudnessEq? = null
    private var preampF = 1f
    private var activeFlag = false
    private var rate = 48000.0

    /** 每个频段 8 个 Float：[L:x1,x2,y1,y2, R:x1,x2,y1,y2]，下标 = 频段下标 * 8 */
    private var bandState = FloatArray(0)

    /** 复用的浮点暂存缓冲，长度 >= frames * channels */
    private var scratch = FloatArray(4096)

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
        java.util.Arrays.fill(bandState, 0f)
        bassState.clear()
        loudState.clear()
    }

    private fun rebuild() {
        val s = settings
        if (!s.enabled) {
            activeFlag = false
            filters = emptyArray()
            bass = null
            loud = null
            return
        }
        val bands = s.bands
        ensureState(bands.size)
        val built = ArrayList<Filter>()
        for ((bi, band) in bands.withIndex()) {
            if (!bandActive(band)) continue
            val b = Biquad()
            b.setCoeffs(band, rate)
            built.add(Filter(b, bi))
        }
        val preamp = 10.0.pow(s.preamp / 20.0)
        var bassObj: VirtualBass? = null
        var amount = s.virtualBass / 100.0
        if (amount > 0) {
            if (amount > 1.0) amount = 1.0
            amount *= VB_MAX_SCALE
            val freq = if (s.virtualBassFreq <= 0) VB_DEFAULT_FREQ else s.virtualBassFreq
            bassObj = VirtualBass(
                (amount * VB_OUT_GAIN).toFloat(),
                min(amount * VB_SUB_PER_AMOUNT, VB_MAX_SUB).toFloat()
            )
            bassObj.setCoeffs(freq, rate)
        }
        // 响度均衡：接在三段 EQ 和虚拟低音之后，按处理后的实际响度拉回目标值
        var loudObj: LoudnessEq? = null
        if (s.loudness) {
            loudObj = LoudnessEq()
            loudObj.setCoeffs(rate)
        }
        if (built.isEmpty() && preamp == 1.0 && bassObj == null && loudObj == null) {
            filters = emptyArray()
            bass = null
            loud = null
            activeFlag = false
            return
        }
        filters = built.toTypedArray()
        bass = bassObj
        loud = loudObj
        preampF = preamp.toFloat()
        activeFlag = true
    }

    private fun ensureState(n: Int) {
        val need = n * 8
        if (bandState.size == need) return
        val fresh = FloatArray(need)
        val copy = min(bandState.size, need)
        if (copy > 0) System.arraycopy(bandState, 0, fresh, 0, copy)
        bandState = fresh
    }

    /**
     * 原地处理交错 16bit PCM。channels 为 1 或 2。
     * 逻辑与 Go Process 一致：preamp -> 虚拟低音 -> 各非 0dB 频段 -> 响度均衡 -> softLimit。
     */
    fun process(samples: ShortArray, frames: Int, channels: Int) {
        if (!activeFlag) return
        if (channels != 1 && channels != 2) return
        val n = frames * channels
        if (n <= 0) return
        if (scratch.size < n) scratch = FloatArray(n)
        val buf = scratch

        // 1) 拷贝并乘前级
        val pre = preampF
        if (pre == 1f) {
            var i = 0
            while (i < n) {
                buf[i] = samples[i].toFloat()
                i++
            }
        } else {
            var i = 0
            while (i < n) {
                buf[i] = samples[i] * pre
                i++
            }
        }

        // 2) 虚拟低音（声道耦合，只能逐帧）
        val bassObj = bass
        if (bassObj != null) processBass(bassObj, buf, frames, channels)

        // 3) 各频段：按频段整块处理，系数/状态全部提成局部变量
        val filterArr = filters
        val fc = filterArr.size
        val states = bandState
        var fi = 0
        if (channels == 2) {
            while (fi < fc) {
                val filter = filterArr[fi]
                val c = filter.coeffs
                val b0 = c.b0; val b1 = c.b1; val b2 = c.b2; val a1 = c.a1; val a2 = c.a2
                val base = filter.band * 8
                var x1l = states[base]; var x2l = states[base + 1]
                var y1l = states[base + 2]; var y2l = states[base + 3]
                var x1r = states[base + 4]; var x2r = states[base + 5]
                var y1r = states[base + 6]; var y2r = states[base + 7]
                var f = 0
                while (f < frames) {
                    val p = f + f
                    val xl = buf[p]
                    val yl = b0 * xl + b1 * x1l + b2 * x2l - a1 * y1l - a2 * y2l
                    x2l = x1l; x1l = xl; y2l = y1l; y1l = yl
                    buf[p] = yl
                    val xr = buf[p + 1]
                    val yr = b0 * xr + b1 * x1r + b2 * x2r - a1 * y1r - a2 * y2r
                    x2r = x1r; x1r = xr; y2r = y1r; y1r = yr
                    buf[p + 1] = yr
                    f++
                }
                states[base] = x1l; states[base + 1] = x2l
                states[base + 2] = y1l; states[base + 3] = y2l
                states[base + 4] = x1r; states[base + 5] = x2r
                states[base + 6] = y1r; states[base + 7] = y2r
                fi++
            }
        } else {
            while (fi < fc) {
                val filter = filterArr[fi]
                val c = filter.coeffs
                val b0 = c.b0; val b1 = c.b1; val b2 = c.b2; val a1 = c.a1; val a2 = c.a2
                val base = filter.band * 8
                var x1 = states[base]; var x2 = states[base + 1]
                var y1 = states[base + 2]; var y2 = states[base + 3]
                var f = 0
                while (f < frames) {
                    val x = buf[f]
                    val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                    x2 = x1; x1 = x; y2 = y1; y1 = y
                    buf[f] = y
                    f++
                }
                states[base] = x1; states[base + 1] = x2
                states[base + 2] = y1; states[base + 3] = y2
                fi++
            }
        }

        // 4) 响度均衡：K 加权测处理后响度，慢速把增益拉回目标
        val loudObj = loud
        if (loudObj != null) processLoudness(loudObj, buf, frames, channels)

        // 5) 写回：有虚拟低音或响度均衡时先过 softLimit，统一四舍五入
        if (bassObj != null || loudObj != null) {
            var i = 0
            while (i < n) {
                var v = buf[i]
                if (v > VB_KNEE_F) {
                    val d = v - VB_KNEE_F
                    v = VB_KNEE_F + d / (1f + d / (32767f - VB_KNEE_F))
                } else if (v < -VB_KNEE_F) {
                    val d = -v - VB_KNEE_F
                    v = -VB_KNEE_F - d / (1f + d / (32767f - VB_KNEE_F))
                }
                val r = if (v >= 0f) (v + 0.5f).toInt() else (v - 0.5f).toInt()
                samples[i] = (if (r > 32767) 32767 else if (r < -32768) -32768 else r).toShort()
                i++
            }
        } else {
            var i = 0
            while (i < n) {
                val v = buf[i]
                val r = if (v >= 0f) (v + 0.5f).toInt() else (v - 0.5f).toInt()
                samples[i] = (if (r > 32767) 32767 else if (r < -32768) -32768 else r).toShort()
                i++
            }
        }
    }

    /** 虚拟低音整块处理，所有系数与延迟线提到局部变量 */
    private fun processBass(bass: VirtualBass, buf: FloatArray, frames: Int, channels: Int) {
        val lp = bass.lp
        val lp2 = bass.lp2
        val hp = bass.hp
        val hp2 = bass.hp2
        val post = bass.post
        val st = bassState

        val l0 = lp.b0; val l1 = lp.b1; val l2 = lp.b2; val la1 = lp.a1; val la2 = lp.a2
        val m0 = lp2.b0; val m1 = lp2.b1; val m2 = lp2.b2; val ma1 = lp2.a1; val ma2 = lp2.a2
        val h0 = hp.b0; val h1 = hp.b1; val h2 = hp.b2; val ha1 = hp.a1; val ha2 = hp.a2
        val k0 = hp2.b0; val k1 = hp2.b1; val k2 = hp2.b2; val ka1 = hp2.a1; val ka2 = hp2.a2
        val p0 = post.b0; val p1 = post.b1; val p2 = post.b2; val pa1 = post.a1; val pa2 = post.a2

        var lx1 = st.lp.x1; var lx2 = st.lp.x2; var ly1 = st.lp.y1; var ly2 = st.lp.y2
        var mx1 = st.lp2.x1; var mx2 = st.lp2.x2; var my1 = st.lp2.y1; var my2 = st.lp2.y2
        var hx1 = st.hp.x1; var hx2 = st.hp.x2; var hy1 = st.hp.y1; var hy2 = st.hp.y2
        var kx1 = st.hp2.x1; var kx2 = st.hp2.x2; var ky1 = st.hp2.y1; var ky2 = st.hp2.y2
        var px1 = st.post.x1; var px2 = st.post.x2; var py1 = st.post.y1; var py2 = st.post.y2
        var dcX = st.dcX; var dcY = st.dcY; var env = st.env

        val dcR = bass.dcR
        val rel = bass.rel
        val out = bass.out
        val sub = bass.sub
        val stereo = channels == 2

        var f = 0
        while (f < frames) {
            val p = if (stereo) f + f else f
            var l = buf[p]
            var r = if (stereo) buf[p + 1] else l

            val x = (l + r) * 0.5f
            val y = x - dcX + dcR * dcY
            dcX = x
            dcY = y

            // lp -> lp2
            val lt = l0 * y + l1 * lx1 + l2 * lx2 - la1 * ly1 - la2 * ly2
            lx2 = lx1; lx1 = y; ly2 = ly1; ly1 = lt
            val m = m0 * lt + m1 * mx1 + m2 * mx2 - ma1 * my1 - ma2 * my2
            mx2 = mx1; mx1 = lt; my2 = my1; my1 = m

            val a = abs(m)
            env *= rel
            if (a > env) env = a

            val subVal = sub * m
            l -= subVal
            r -= subVal

            var h: Float
            if (env <= VB_GATE_F) {
                // h = post(hp2(hp(0))) * out
                val hv = h1 * hx1 + h2 * hx2 - ha1 * hy1 - ha2 * hy2
                hx2 = hx1; hx1 = 0f; hy2 = hy1; hy1 = hv
                val kw = k0 * hv + k1 * kx1 + k2 * kx2 - ka1 * ky1 - ka2 * ky2
                kx2 = kx1; kx1 = hv; ky2 = ky1; ky1 = kw
                val pw = p0 * kw + p1 * px1 + p2 * px2 - pa1 * py1 - pa2 * py2
                px2 = px1; px1 = kw; py2 = py1; py1 = pw
                h = pw * out
            } else {
                var u = m / env
                u = u * (1f + VB_DRIVE_F) / (1f + VB_DRIVE_F * abs(u))
                val u2 = u * u
                val t2 = 2f * u2 - 1f
                val t3 = u * (4f * u2 - 3f)
                val t4 = 2f * u * t3 - t2
                h = (VB_W2_F * t2 + VB_W3_F * t3 + VB_W4_F * t4) * VB_WNORM_F
                var gate = (env - VB_GATE_F) * (1f / (VB_GATE_F * 3f))
                if (gate > 1f) gate = 1f
                val lvl = env * (2f * VB_REF_F) / (env + VB_REF_F)
                h *= lvl * gate
                val hv = h0 * h + h1 * hx1 + h2 * hx2 - ha1 * hy1 - ha2 * hy2
                hx2 = hx1; hx1 = h; hy2 = hy1; hy1 = hv
                val kw = k0 * hv + k1 * kx1 + k2 * kx2 - ka1 * ky1 - ka2 * ky2
                kx2 = kx1; kx1 = hv; ky2 = ky1; ky1 = kw
                val pw = p0 * kw + p1 * px1 + p2 * px2 - pa1 * py1 - pa2 * py2
                px2 = px1; px1 = kw; py2 = py1; py1 = pw
                h = pw * out
            }

            buf[p] = l + h
            if (stereo) buf[p + 1] = r + h
            f++
        }

        st.lp.x1 = lx1; st.lp.x2 = lx2; st.lp.y1 = ly1; st.lp.y2 = ly2
        st.lp2.x1 = mx1; st.lp2.x2 = mx2; st.lp2.y1 = my1; st.lp2.y2 = my2
        st.hp.x1 = hx1; st.hp.x2 = hx2; st.hp.y1 = hy1; st.hp.y2 = hy2
        st.hp2.x1 = kx1; st.hp2.x2 = kx2; st.hp2.y1 = ky1; st.hp2.y2 = ky2
        st.post.x1 = px1; st.post.x2 = px2; st.post.y1 = py1; st.post.y2 = py2
        st.dcX = dcX; st.dcY = dcY; st.env = env
    }

    /** 响度均衡整块处理：K 加权测 200ms 窗口响度，平滑把增益拉回 -9 LUFS */
    private fun processLoudness(loud: LoudnessEq, buf: FloatArray, frames: Int, channels: Int) {
        val shelfL = loud.shelfL
        val shelfR = loud.shelfR
        val hpL = loud.hpL
        val hpR = loud.hpR
        val st = loudState

        val sl0 = shelfL.b0; val sl1 = shelfL.b1; val sl2 = shelfL.b2; val sla1 = shelfL.a1; val sla2 = shelfL.a2
        val hl0 = hpL.b0; val hl1 = hpL.b1; val hl2 = hpL.b2; val hla1 = hpL.a1; val hla2 = hpL.a2
        val sr0 = shelfR.b0; val sr1 = shelfR.b1; val sr2 = shelfR.b2; val sra1 = shelfR.a1; val sra2 = shelfR.a2
        val hr0 = hpR.b0; val hr1 = hpR.b1; val hr2 = hpR.b2; val hra1 = hpR.a1; val hra2 = hpR.a2

        val sstL = st.shelfL
        val hstL = st.hpL
        val sstR = st.shelfR
        val hstR = st.hpR
        var slx1 = sstL.x1; var slx2 = sstL.x2; var sly1 = sstL.y1; var sly2 = sstL.y2
        var hlx1 = hstL.x1; var hlx2 = hstL.x2; var hly1 = hstL.y1; var hly2 = hstL.y2
        var srx1 = sstR.x1; var srx2 = sstR.x2; var sry1 = sstR.y1; var sry2 = sstR.y2
        var hrx1 = hstR.x1; var hrx2 = hstR.x2; var hry1 = hstR.y1; var hry2 = hstR.y2

        val stereo = channels == 2
        val blockFrames = loud.blockFrames
        var f = 0
        while (f < frames) {
            val p = if (stereo) f + f else f
            val xl = buf[p]
            // K 加权：highshelf -> highpass
            val sl = sl0 * xl + sl1 * slx1 + sl2 * slx2 - sla1 * sly1 - sla2 * sly2
            slx2 = slx1; slx1 = xl; sly2 = sly1; sly1 = sl
            val yl = hl0 * sl + hl1 * hlx1 + hl2 * hlx2 - hla1 * hly1 - hla2 * hly2
            hlx2 = hlx1; hlx1 = sl; hly2 = hly1; hly1 = yl
            var e = yl * yl

            if (stereo) {
                val xr = buf[p + 1]
                val sr = sr0 * xr + sr1 * srx1 + sr2 * srx2 - sra1 * sry1 - sra2 * sry2
                srx2 = srx1; srx1 = xr; sry2 = sry1; sry1 = sr
                val yr = hr0 * sr + hr1 * hrx1 + hr2 * hrx2 - hra1 * hry1 - hra2 * hry2
                hrx2 = hrx1; hrx1 = sr; hry2 = hry1; hry1 = yr
                e += yr * yr
            }
            st.blockSum += e
            st.blockFrames++

            val g = st.gain
            buf[p] = xl * g
            if (stereo) buf[p + 1] = buf[p + 1] * g
            st.gain = g + st.step

            if (st.blockFrames >= blockFrames) updateLoudGain(st, blockFrames)
            f++
        }

        sstL.x1 = slx1; sstL.x2 = slx2; sstL.y1 = sly1; sstL.y2 = sly2
        hstL.x1 = hlx1; hstL.x2 = hlx2; hstL.y1 = hly1; hstL.y2 = hly2
        sstR.x1 = srx1; sstR.x2 = srx2; sstR.y1 = sry1; sstR.y2 = sry2
        hstR.x1 = hrx1; hstR.x2 = hrx2; hstR.y1 = hry1; hstR.y2 = hry2
    }

    /** 一个 100ms 块结束时重算目标增益，并为下一块生成逐采样线性插值 */
    private fun updateLoudGain(st: LoudState, blockFrames: Int) {
        if (st.blockFrames == 0) return
        st.ring[st.ringIdx] = st.blockSum / st.blockFrames
        st.ringIdx = (st.ringIdx + 1) % LOUD_BLOCKS
        if (st.filled < LOUD_BLOCKS) st.filled++
        st.blockSum = 0f
        st.blockFrames = 0

        var sum = 0f
        for (i in 0 until st.filled) sum += st.ring[i]
        // 以满幅 S16(32768) 为 0 dBFS，换算成 LUFS
        val m = sum.toDouble() / (st.filled * 32768.0 * 32768.0)
        if (m <= 1e-12) return
        val lufs = LOUD_REF_OFFSET + 10.0 * log10(m)
        if (lufs < LOUD_GATE_LUFS) return

        var want = LOUD_TARGET_LUFS - lufs
        if (want < LOUD_MIN_GAIN_DB) want = LOUD_MIN_GAIN_DB
        else if (want > LOUD_MAX_GAIN_DB) want = LOUD_MAX_GAIN_DB
        val stepDb = if (want > st.gainDb) LOUD_RISE_STEP else LOUD_FALL_STEP
        val diff = want - st.gainDb
        if (diff > stepDb) st.gainDb += stepDb
        else if (diff < -stepDb) st.gainDb -= stepDb
        else st.gainDb = want
        // 从当前实际增益平滑过渡到新增益，避免块边界出现音量台阶
        st.step = (10.0.pow(st.gainDb / 20.0).toFloat() - st.gain) / blockFrames
    }
}

private fun bandActive(band: PlayerEq.Band): Boolean = band.gain != 0.0 && band.freq > 0.0

private const val VB_DEFAULT_FREQ = 100.0
private const val VB_OUT_GAIN = 4.0
private const val VB_MAX_SCALE = 2.5
private const val VB_SUB_PER_AMOUNT = 0.4
private const val VB_MAX_SUB = 0.8
private const val VB_GATE_F = 96f
private const val VB_REF_F = 6000f
private const val VB_DRIVE_F = 1.5f
private const val VB_W2_F = 1.0f
private const val VB_W3_F = 0.6f
private const val VB_W4_F = 0.3f
private const val VB_WNORM_F = 1.0f / (VB_W2_F + VB_W3_F + VB_W4_F)
private const val VB_KNEE_F = 26000f

// 响度均衡参数，与 Go 端 player/eq.go 保持一致
private const val LOUD_TARGET_LUFS = -9.0
private const val LOUD_REF_OFFSET = -0.691
private const val LOUD_GATE_LUFS = -70.0
private const val LOUD_MIN_GAIN_DB = -12.0
private const val LOUD_MAX_GAIN_DB = 12.0
private const val LOUD_BLOCK_SEC = 0.1
private const val LOUD_BLOCKS = 2
private const val LOUD_RISE_STEP = 0.3
private const val LOUD_FALL_STEP = 1.5
