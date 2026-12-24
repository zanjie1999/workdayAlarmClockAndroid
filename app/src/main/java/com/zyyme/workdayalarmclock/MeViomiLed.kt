package com.zyyme.workdayalarmclock

import java.io.File

/**
 * 云米音箱灯环（viomi）控制：直接写 sysfs
 *
 * 依据反编译的 viomi.com.viomiaiface.utils.LedUtil：
 *   - 12 颗 RGB LED，共 36 个节点 /sys/class/leds/led1..led36/brightness，值 0..255（节点权限 0777）
 *   - 每颗 LED i（0..11）的三个节点顺序是 B、R、G：
 *       led(3i+1) = B，led(3i+2) = R，led(3i+3) = G
 *   - 云米 App 自己就是普通应用，直接用 FileWriter 往这些节点写文本
 *
 * 每次写入前内部记录每颗灯当前颜色，同一颜色重复设置不会重复写文件。
 */
object MeViomiLed {
    const val LED_COUNT = 12
    const val HALF_COUNT = LED_COUNT / 2
    const val MAX_BRIGHTNESS = 255

    private const val LEDS_DIR = "/sys/class/leds"
    private val lock = Any()

    /** 当前设备是否有这套灯环节点且可写；不是云米音箱时内部直接跳过 */
    internal val available: Boolean by lazy {
        File(LEDS_DIR, "led1/brightness").canWrite() &&
            File(LEDS_DIR, "led${LED_COUNT * 3}/brightness").canWrite()
    }

    /** 每颗灯已写入的颜色（0xRRGGBB，0 为熄灭）；-1 表示未知，下次强制写 */
    private val ledState = IntArray(LED_COUNT) { -1 }

    /** 36 个亮度节点（下标 1..36），预建 File 对象，避免每次写灯都拼路径 */
    private val nodeFiles = Array(LED_COUNT * 3 + 1) { i ->
        if (i == 0) null else File(LEDS_DIR, "led$i/brightness")
    }

    /**
     * 把全部 12 颗 LED 设置成同一个颜色。
     * r、g、b 取值 0..255，越界会被夹到范围内。
     * 非本设备（节点不存在/不可写）时不做任何操作，直接返回 false。
     *
     * @return 需要写的节点全部成功返回 true
     */
    @JvmStatic
    fun setAll(r: Int, g: Int, b: Int): Boolean = applyMask((1 shl LED_COUNT) - 1, r, g, b)

    /** 全部灯熄灭，等价于 setAll(0, 0, 0) */
    @JvmStatic
    fun off(): Boolean = applyMask(0, 0, 0, 0)

    /**
     * 两侧各 HALF_COUNT(6) 颗，从两端亮：每侧亮 count 颗（0..6）。
     * 亮起的是 0..count-1 和 LED_COUNT-count..LED_COUNT-1，共 2*count 颗。
     * 只写颜色有变化的灯，适合跟着播放响度实时刷新。
     */
    @JvmStatic
    fun setBothEnds(count: Int, r: Int, g: Int, b: Int): Boolean {
        val n = count.coerceIn(0, HALF_COUNT)
        var mask = 0
        for (i in 0 until n) {
            mask = mask or (1 shl i) or (1 shl (LED_COUNT - 1 - i))
        }
        return applyMask(mask, r, g, b)
    }

    private fun applyMask(mask: Int, r: Int, g: Int, b: Int): Boolean {
        if (!available) return false
        val red = r.coerceIn(0, MAX_BRIGHTNESS)
        val green = g.coerceIn(0, MAX_BRIGHTNESS)
        val blue = b.coerceIn(0, MAX_BRIGHTNESS)
        val lit = (red shl 16) or (green shl 8) or blue
        synchronized(lock) {
            var ok = true
            for (i in 0 until LED_COUNT) {
                val want = if ((mask shr i) and 1 != 0) lit else 0
                if (ledState[i] == want) continue
                ledState[i] = -1
                val written = if (want == 0) writeLed(i, 0, 0, 0) else writeLed(i, red, green, blue)
                if (written) ledState[i] = want else ok = false
            }
            return ok
        }
    }

    private fun writeLed(ledIndex: Int, r: Int, g: Int, b: Int): Boolean {
        val base = ledIndex * 3 + 1
        var ok = true
        if (!writeNode(base, b)) ok = false
        if (!writeNode(base + 1, r)) ok = false
        if (!writeNode(base + 2, g)) ok = false
        return ok
    }

    private fun writeNode(index: Int, value: Int): Boolean = try {
        nodeFiles[index]!!.writeText(value.toString())
        true
    } catch (t: Throwable) {
        false
    }
}
