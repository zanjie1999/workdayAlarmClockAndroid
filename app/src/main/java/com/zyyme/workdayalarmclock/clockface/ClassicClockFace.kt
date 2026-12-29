package com.zyyme.workdayalarmclock.clockface

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.zyyme.workdayalarmclock.CircularMusicProgressView
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.R
import java.text.SimpleDateFormat

/**
 * 经典数字表盘：时间/日期/顶部歌词条 + 圆屏音乐进度环 + 缩小时钟。
 * 布局与格式规则全部在组件内部，外层只提交 [ClockFaceState]。
 */
class ClassicClockFace @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), ClockFace {

    private companion object {
        /** 缩小时钟时日期那一行往下压一点，缩小的倍数 */
        const val SHRINK_DATE_TOP_PADDING_RATIO = 0.30f

        const val OPTION_DARK = "dark"
        const val OPTION_NO_SECONDS = "no_seconds"
        const val OPTION_SHRINK = "shrink"
    }

    private val rootLayout: LinearLayout
    private val tvTop: TextView
    private val tvTime: TextView
    private val tvDate: TextView
    private val circularMusicProgress: CircularMusicProgressView

    override val view: View get() = this

    private var isVerticalLayout = false
    private var isRoundScreen = false
    private var clockContentHeight = 0
    private var lyricsBarHeight = 0
    private var showLyricsBar = false
    private var lyricsBarActive = false

    private var shrinkClock = 0
    /** 上一次真正生效的缩小值，用来判断布局要不要重算 */
    private var appliedShrink = 0

    // 圆屏几何：圆心永远在 (W/2, W/2)，半径 R = W/2；圆切屏只是底部被裁掉，圆心位置不变
    private var roundScreenW = 0
    private var roundScreenH = 0
    private var roundTopPadding = 0
    private var roundBottomPadding = 0
    /** 圆屏默认的文字左右边距（不缩小时用） */
    private var roundTextPadding = 0
    private var roundEdgePadding = 0

    private var showSeconds = true
    private var is24Hour = false
    private var sdfHmsmde = SimpleDateFormat("h:mm:ss.M月d日 E")

    init {
        LayoutInflater.from(context).inflate(R.layout.view_classic_clock_face, this, true)
        rootLayout = findViewById(R.id.root_layout)
        tvTop = findViewById(R.id.tv_top)
        tvTime = findViewById(R.id.tv_time)
        tvDate = findViewById(R.id.tv_date)
        circularMusicProgress = findViewById(R.id.circular_music_progress)
        shrinkClock = MeSettings.getInt(context, MeSettings.KEY_CLOCK_SHRINK, 0).coerceIn(0, 10)
        setupClockTextAutoSize()
    }

    override fun setGeometry(geometry: FaceGeometry) {
        isRoundScreen = geometry.isRound
        isVerticalLayout = geometry.isVertical || geometry.isRound
        circularMusicProgress.visibility = if (geometry.isRound) View.VISIBLE else View.GONE

        var realHeightPixels = geometry.height
        val realWidthPixels = geometry.width
        if (geometry.isRound) {
            // 圆形屏幕 增加上下边距
            val textHorizontalPadding = 10
            val edgeHorizontalPadding = (realWidthPixels / 7) + textHorizontalPadding
            tvTop.setPadding(edgeHorizontalPadding, tvTop.paddingTop, edgeHorizontalPadding, tvTop.paddingBottom)
            tvTime.setPadding(textHorizontalPadding, tvTime.paddingTop, textHorizontalPadding, tvTime.paddingBottom)
            tvDate.setPadding(edgeHorizontalPadding, tvDate.paddingTop, edgeHorizontalPadding, tvDate.paddingBottom)
            // 圆屏几何记下来，缩小时钟要按弦宽重算左右边距
            roundScreenW = realWidthPixels
            roundScreenH = realHeightPixels
            roundTextPadding = textHorizontalPadding
            roundEdgePadding = edgeHorizontalPadding
            applyRoundVerticalLayout()
            realHeightPixels = clockContentHeight
        } else {
            // 从圆屏切回普通布局时把上下边距还回去，别留着上一次的
            rootLayout.setPadding(0, 0, 0, 0)
        }
        if (geometry.isRound || geometry.isVertical) {
            // 圆屏、竖屏：顶部一直有这一条
            tvTime.layoutParams.height = (realHeightPixels * 0.5).toInt()
            tvTop.layoutParams.height = (realHeightPixels * 0.25).toInt()
            tvTop.visibility = View.VISIBLE
            showLyricsBar = true
        } else {
            // 横屏：顶部条按需显示，收起时 tvTime 用两份高度
            tvTime.layoutParams.height = (realHeightPixels * 0.75).toInt()
            tvTop.layoutParams.height = 0
            tvTop.visibility = View.GONE
            showLyricsBar = false
        }
        tvDate.layoutParams.height = (realHeightPixels * 0.25).toInt()
        clockContentHeight = realHeightPixels
        lyricsBarHeight = (realHeightPixels * 0.25).toInt()

        // 时间格式：圆屏按横屏走，竖屏才换行；这里必须在圆屏判定之后算
        applyClockTimeFormat()
        setupClockTextAutoSize()
        // 顶部条是否显示取决于这首歌有没有歌词/天气预警，可能和上面按方向算出来的不一样
        // 高度刚按新屏幕重算过，这里必须强制走一遍，不然缩小模式会留着旧高度
        applyClockTopBarLayout(true)
    }

    override fun options(): List<ClockFaceOption> {
        val dark = !MeSettings.isEnabled(context, MeSettings.KEY_WHITE)
        val noSeconds = MeSettings.isEnabled(context, MeSettings.KEY_TSS)
        return listOf(
            ClockFaceOption(OPTION_DARK, "暗色模式", if (dark) "开" else "关"),
            ClockFaceOption(OPTION_NO_SECONDS, "时钟不显示秒", if (noSeconds) "开" else "关"),
            ClockFaceOption(OPTION_SHRINK, "缩小时钟", if (shrinkClock > 0) shrinkClock.toString() else "关")
        )
    }

    override fun onOptionClick(id: String) {
        when (id) {
            OPTION_DARK -> {
                MeSettings.setEnabled(context, MeSettings.KEY_WHITE, !MeSettings.isEnabled(context, MeSettings.KEY_WHITE))
            }
            OPTION_NO_SECONDS -> {
                MeSettings.setEnabled(context, MeSettings.KEY_TSS, !MeSettings.isEnabled(context, MeSettings.KEY_TSS))
            }
            OPTION_SHRINK -> {
                shrinkClock = if (shrinkClock >= 10) 0 else shrinkClock + 1
                MeSettings.setInt(context, MeSettings.KEY_CLOCK_SHRINK, shrinkClock)
                if (shrinkClock > 0 && MeSettings.isEnabled(context, MeSettings.KEY_LYRICS)) {
                    MeSettings.setEnabled(context, MeSettings.KEY_LYRICS, false)
                    MeService.me?.syncLyricsSetting()
                }
                // 缩小开关会改变时间/日期要不要换行，格式得跟着重算
                applyClockTimeFormat()
                // 圆屏上缩小与否决定上下边距（贴边 / H/8），可用高度跟着变
                applyRoundVerticalLayout()
                applyClockTopBarLayout(true)
            }
        }
    }

    override fun handleNotificationTouch(event: MotionEvent): Boolean = false

    override fun setDarkTheme(dark: Boolean) {
        val foreground = if (dark) Color.WHITE else Color.BLACK
        tvTop.setTextColor(foreground)
        tvTime.setTextColor(foreground)
        tvDate.setTextColor(foreground)
    }

    override fun submitState(state: ClockFaceState) {
        if (state.showSeconds != showSeconds || state.is24Hour != is24Hour) {
            showSeconds = state.showSeconds
            is24Hour = state.is24Hour
            applyClockTimeFormat()
        }
        val hmsmde = sdfHmsmde.format(state.now).split(".")
        setTextIfChanged(tvTime, hmsmde[0])
        val millis = state.playbackPositionMs
        val duration = state.playbackDurationMs
        circularMusicProgress.setProgress(millis, duration)

        lyricsBarActive = state.lyricsActive
        // 歌词固定只走顶部条，tvDate 不再放歌词
        // 这首歌有歌词（或来了天气预警）时这条常驻占位，里面有没有字按下面的刷新逻辑
        // 缩小时钟下顶部条是收起的，这条不用刷
        if (appliedShrink == 0) {
            if (state.lyricsActive) {
                val text = state.lyricsText
                if (tvTop.text.toString() != text) tvTop.text = text
            } else if (tvTop.text.isNotEmpty()) {
                tvTop.text = ""
            }
        }
        // 切歌后歌词是异步加载的，加载完/清空时高度要跟着切换
        applyClockTopBarLayout()

        // 临时消息显示期间不刷新日期行（和之前的逻辑一致）
        if (state.message != null) return

        val batInfo = state.batteryText
        val playTime = millis?.let {
            String.format("%2d:%02d", it / 60000, (it % 60000) / 1000)
        }
        if (appliedShrink > 0 && state.captionText != null) {
            // 缩小时钟下顶部条没了，小智字幕借日期这一行显示（和以前的逻辑一样）
            setTextIfChanged(tvDate, state.captionText)
        } else if (isRoundScreen && appliedShrink > 0) {
            // 圆屏缩小时钟：日期不显示，这一行只留给电量/播放进度/小智这些
            setTextIfChanged(tvDate, batInfo + (playTime?.let { " ▷$it" } ?: ""))
        } else if (state.lyricsActive) {
            if (isVerticalLayout && appliedShrink == 0) {
                // 竖屏/圆屏：有电量就另起一行；没有电量时不换行，
                // 该行的播放时间也跟在星期后面，不留空行
                val playSuffix = playTime?.let { "▷$it" }.orEmpty()
                val text = if (batInfo.isBlank()) {
                    hmsmde[1] + (playSuffix.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
                } else {
                    hmsmde[1] + "\n" + (batInfo + playSuffix).trimEnd()
                }
                setTextIfChanged(tvDate, text)
            } else {
                setTextIfChanged(tvDate, batInfo + hmsmde[1] + (playTime?.let { " ▷$it" } ?: ""))
            }
        } else if (showLyricsBar) {
            setTextIfChanged(tvTop, batInfo + (playTime?.let { "▷$it" } ?: ""))
            setTextIfChanged(tvDate, hmsmde[1])
        } else {
            setTextIfChanged(tvDate, batInfo + hmsmde[1] + (playTime?.let { " ▷$it" } ?: ""))
        }
        // 日期行数跟着内容走：只有日期时锁成一行（不让它自己折行），
        // 带电量或播放进度时才放开第二行
        val dateLines = tvDate.text.count { it == '\n' } + 1
        if (tvDate.maxLines != dateLines) tvDate.maxLines = dateLines
    }

    override fun showMessage(message: String) {
        if (showLyricsBar && !lyricsBarActive) {
            tvTop.text = message
        } else {
            tvDate.text = message
        }
    }

    override fun setVisible(visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (rootLayout.visibility != target) rootLayout.visibility = target
        // 圆屏那圈环形进度也算时间层的一部分，收起来时一起藏
        val progressTarget = if (visible && isRoundScreen) View.VISIBLE else View.GONE
        if (circularMusicProgress.visibility != progressTarget) {
            circularMusicProgress.visibility = progressTarget
        }
    }

    override fun onActiveChanged(active: Boolean) = Unit

    /**
     * 全屏时顶部条是否显示：圆屏/竖屏一直有，横屏只有在要显示歌词或天气预警时才有。
     * 收起时把占位还给 tvTime（tvTime 用两份高度切换）。
     * 缩小时钟生效时顶部条一律收起，时间和日期各占 1/(N+2)，中间的空白用 tvDate 的上边距顶出来。
     * 圆屏下两块文字的左右边距按弦宽算，越靠上下边缘留得越多，保证不出圈。
     */
    private fun applyClockTopBarLayout(force: Boolean = false) {
        if (clockContentHeight <= 0) return
        val shrink = shrinkClock
        val showTop = shrink == 0 && (isRoundScreen || isVerticalLayout || lyricsBarActive)
        if (!force && showTop == showLyricsBar && shrink == appliedShrink) return
        showLyricsBar = showTop
        appliedShrink = shrink
        tvTop.visibility = if (showTop) View.VISIBLE else View.GONE
        tvTop.layoutParams.height = if (showTop) lyricsBarHeight else 0
        if (shrink > 0) {
            val slot = clockContentHeight / (shrink + 2)
            tvTime.layoutParams.height = slot
            tvDate.layoutParams.height = slot
            // 日期顶到屏幕底部，中间那段留空露壁纸；高度总和正好是可用高度，weight 分不到余量
            val gap = (clockContentHeight - slot * 2).coerceAtLeast(0)
            (tvDate.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != gap) {
                    lp.topMargin = gap
                    tvDate.layoutParams = lp
                }
            }
            // 日期的字缩小一点 和时间统一字重（手搓的时间字体比较细）
            val dateTopPad = (slot * SHRINK_DATE_TOP_PADDING_RATIO).toInt()
            if (isRoundScreen) {
                // 圆屏贴边显示：按文字块中线取弦宽
                val radius = roundScreenW / 2f
                val timeCenter = roundTopPadding + slot / 2f
                val dateCenter = roundScreenH - roundBottomPadding - slot / 2f
                val padTime = roundHorizontalPad(radius, radius - timeCenter)
                val padDate = roundHorizontalPad(radius, dateCenter - radius)
                tvTime.setPadding(padTime, tvTime.paddingTop, padTime, tvTime.paddingBottom)
                tvDate.setPadding(padDate, dateTopPad, padDate, tvDate.paddingBottom)
            } else {
                tvDate.setPadding(tvDate.paddingLeft, dateTopPad, tvDate.paddingRight, tvDate.paddingBottom)
            }
        } else {
            tvTime.layoutParams.height = (clockContentHeight * (if (showTop) 0.5 else 0.75)).toInt()
            tvDate.layoutParams.height = (clockContentHeight * 0.25).toInt()
            (tvDate.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != 0) {
                    lp.topMargin = 0
                    tvDate.layoutParams = lp
                }
            }
            if (isRoundScreen) {
                // 缩小时钟关掉后把圆屏原来那套固定边距还回去
                tvTime.setPadding(roundTextPadding, tvTime.paddingTop, roundTextPadding, tvTime.paddingBottom)
                tvDate.setPadding(roundEdgePadding, 0, roundEdgePadding, tvDate.paddingBottom)
            } else {
                tvDate.setPadding(tvDate.paddingLeft, 0, tvDate.paddingRight, tvDate.paddingBottom)
            }
        }
        tvTop.requestLayout()
        tvTime.requestLayout()
        tvDate.requestLayout()
    }

    /**
     * 圆屏上下边距：不缩小时按 H/8 收进来（圆切屏按 W-H 保持上下到圆心等距）；
     * 缩小时钟时贴着圆环内沿，边距取圆环线宽，正好让文字压在进度条里面。
     */
    private fun applyRoundVerticalLayout() {
        if (!isRoundScreen || roundScreenH <= 0) return
        val shrink = shrinkClock
        val top: Int
        val bottom: Int
        if (shrink > 0) {
            top = circularMusicProgress.strokeWidthPx.toInt()
            bottom = top
        } else {
            top = roundScreenH / 8
            bottom = (top - (roundScreenW - roundScreenH).coerceAtLeast(0)).coerceAtLeast(0)
        }
        roundTopPadding = top
        roundBottomPadding = bottom
        rootLayout.setPadding(0, top, 0, bottom)
        clockContentHeight = roundScreenH - top - bottom
        lyricsBarHeight = (clockContentHeight * 0.25).toInt()
    }

    /**
     * 圆屏上距圆心 y 处要留的左右边距：pad = R - √(R² - y²)，也就是弦宽之外剩下的那截。
     * y 传该行离圆心更远的那条边的距离，这样整块文字都在圆里。
     */
    private fun roundHorizontalPad(radius: Float, y: Float): Int {
        val d = y.coerceIn(-radius, radius)
        val half = kotlin.math.sqrt((radius * radius - d * d).coerceAtLeast(0f))
        return (radius - half).toInt().coerceAtLeast(0)
    }

    /** 按"不显示秒/24小时制"和当前布局重算时间格式，改完立刻生效 */
    private fun applyClockTimeFormat() {
        val flag24 = is24Hour
        val hour = if (flag24) "H:mm" else "h:mm"
        // 圆屏走横屏格式（时间一行）；不是圆屏才看比例决定竖屏格式，竖屏时秒单独一行。
        // 缩小时钟生效时也按横屏走，时间和日期都不换行
        // 日期一直是"12月1日 周二"，要不要换行由 tvDate 的 maxLines 按内容决定
        val portraitFormat = isVerticalLayout && !isRoundScreen && shrinkClock == 0
        sdfHmsmde = if (portraitFormat && showSeconds) {
            SimpleDateFormat("$hour\nss.M月d日 E")
        } else if (portraitFormat) {
            // 不显示秒时用MD3锁屏时钟风格
            SimpleDateFormat((if (flag24) "HH" else "hh") + "\nmm.M月d日 E")
        } else {
            SimpleDateFormat(if (showSeconds) "$hour:ss.M月d日 E" else "$hour.M月d日 E")
        }
        tvTime.maxLines = if (portraitFormat) 2 else 1
    }

    private fun setupClockTextAutoSize() {
        // 修改字号需要同步修改
        setUniformAutoSize(tvTop, 8, 80)
        setUniformAutoSize(tvTime, 18, 400)
        setUniformAutoSize(tvDate, 8, 80)
    }

    private fun setUniformAutoSize(textView: TextView, minSp: Int, maxSp: Int) {
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            textView,
            minSp,
            maxSp,
            1,
            TypedValue.COMPLEX_UNIT_SP
        )
    }

    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }
}
