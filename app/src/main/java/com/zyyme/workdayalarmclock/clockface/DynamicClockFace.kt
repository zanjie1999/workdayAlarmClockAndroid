package com.zyyme.workdayalarmclock.clockface

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.R
import com.zyyme.workdayalarmclock.endActionCompat
import java.util.Calendar

/**
 * 灵动数字表盘：透明底，数字直接画在壁纸/投屏上。
 * 顶部浮动通知条（歌词 / 小智字幕 / 临时消息）复用播放控件面板样式，可上划隐藏，内容变化后再出现。
 */
class DynamicClockFace @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), ClockFace {

    companion object {
        const val OPTION_PALETTE = "palette"
        val PALETTE_NAMES = arrayOf(
            "冰川蓝", "薰衣草紫", "樱花粉", "莓果粉", "柠檬黄", "珊瑚红", "日落橙", "森林绿", "湖水青", "液态玻璃"
        )
        private val PALETTE_ACCENTS = intArrayOf(
            0xFF50A2EC.toInt(),
            0xFFAB8FFE.toInt(),
            0xFFFF7093.toInt(),
            0xFFDF69B5.toInt(),
            0xFFFEDA4E.toInt(),
            0xFFFF857D.toInt(),
            0xFFFFA159.toInt(),
            0xFF71DF89.toInt(),
            0xFF33D0D9.toInt(),
            // 液态玻璃不使用纯色主题，占位保持索引对齐
            0xFFFFFFFF.toInt()
        )
    }

    override val view: View get() = this

    private val digits = DynamicDigits()
    private val digitView = DigitView(context)
    private val banner = TextView(context)

    private var geometry: FaceGeometry? = null
    private var shape: DigitShape? = null
    private var stacked = false

    private var hour = -1
    private var minute = -1
    private var paletteIndex = MeSettings.getInt(context, MeSettings.KEY_DYNAMIC_PALETTE, 0)
        .coerceIn(0, PALETTE_ACCENTS.lastIndex)

    private var active = true
    private var contentVisible = true

    // 浮动通知条状态
    private var currentContent: String? = null
    /** 被用户上划隐藏的内容；内容变化后重新显示 */
    private var dismissedContent: String? = null
    private var bannerShown = false
    private var draggingBanner = false
    private var dragStartY = 0f
    private var dragStartTranslation = 0f
    private var bannerVelocityTracker: VelocityTracker? = null

    init {
        addView(digitView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        banner.apply {
            setBackgroundResource(R.drawable.bg_player_panel)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isClickable = false
            isFocusable = false
            visibility = View.INVISIBLE
            val density = resources.displayMetrics.density
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
        }
        addView(banner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP
        })
    }

    override fun setGeometry(geometry: FaceGeometry) {
        this.geometry = geometry
        shape = DigitShape(geometry)
        stacked = !geometry.isRound && (geometry.isVertical || geometry.height > geometry.width)
        val density = resources.displayMetrics.density
        val horizontal = if (geometry.isRound) geometry.width / 5 else (16 * density).toInt()
        val top = if (geometry.isRound) {
            (geometry.height / 8).coerceAtLeast((10 * density).toInt())
        } else {
            (12 * density).toInt()
        }
        val lp = banner.layoutParams as LayoutParams
        if (lp.leftMargin != horizontal || lp.rightMargin != horizontal || lp.topMargin != top) {
            lp.leftMargin = horizontal
            lp.rightMargin = horizontal
            lp.topMargin = top
            banner.layoutParams = lp
        }
        digitView.invalidate()
    }

    override fun setDarkTheme(dark: Boolean) = Unit

    override fun submitState(state: ClockFaceState) {
        val calendar = Calendar.getInstance()
        calendar.time = state.now
        val nextHour = if (state.is24Hour) {
            calendar.get(Calendar.HOUR_OF_DAY)
        } else {
            calendar.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        }
        val nextMinute = calendar.get(Calendar.MINUTE)
        val now = SystemClock.uptimeMillis()
        if (nextHour != hour || nextMinute != minute) {
            val animate = hour >= 0 &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled())
            digits.setTime(nextHour, nextMinute, now, animate)
            hour = nextHour
            minute = nextMinute
        }
        val content = state.message?.takeIf { it.isNotEmpty() }
            ?: state.captionText?.takeIf { it.isNotEmpty() }
            ?: state.lyricsText.takeIf { state.lyricsActive && it.isNotEmpty() }
        updateBannerContent(content)
        digitView.invalidate()
    }

    override fun showMessage(message: String) {
        if (message.isNotEmpty()) updateBannerContent(message)
    }

    override fun setVisible(visible: Boolean) {
        contentVisible = visible
        visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) digitView.invalidate()
    }

    override fun onActiveChanged(active: Boolean) {
        this.active = active
        if (active) digitView.invalidate()
    }

    override fun options(): List<ClockFaceOption> =
        listOf(ClockFaceOption(OPTION_PALETTE, "主题色", PALETTE_NAMES[paletteIndex]))

    override fun onOptionClick(id: String) {
        if (id != OPTION_PALETTE) return
        paletteIndex = (paletteIndex + 1) % PALETTE_ACCENTS.size
        MeSettings.setInt(context, MeSettings.KEY_DYNAMIC_PALETTE, paletteIndex)
        digitView.invalidate()
    }

    override fun handleNotificationTouch(event: MotionEvent): Boolean {
        val bannerInteractive = bannerShown && currentContent != null && visibility == View.VISIBLE
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!bannerInteractive) return false
                // 小屏手表上通知条本身很小，命中区域往外放宽一圈更好按
                val touchSlop = dp(12)
                val top = banner.top + banner.translationY
                val bottom = banner.bottom + banner.translationY
                if (event.x < banner.left - touchSlop || event.x > banner.right + touchSlop ||
                    event.y < top - touchSlop || event.y > bottom + touchSlop
                ) {
                    return false
                }
                draggingBanner = true
                dragStartY = event.y
                dragStartTranslation = banner.translationY
                banner.animate().cancel()
                bannerVelocityTracker?.recycle()
                bannerVelocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!draggingBanner) return false
                bannerVelocityTracker?.addMovement(event)
                val dy = event.y - dragStartY
                banner.translationY = minOf(0f, dragStartTranslation + dy)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!draggingBanner) return false
                draggingBanner = false
                val tracker = bannerVelocityTracker
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val velocityY = tracker?.yVelocity ?: 0f
                tracker?.recycle()
                bannerVelocityTracker = null
                // 上滑距离不用很大，或者快速轻扫一下也能收起
                val threshold = (banner.height * 0.35f)
                    .coerceIn(dp(8).toFloat(), dp(24).toFloat())
                val flingThreshold = dp(350).toFloat()
                val dy = event.y - dragStartY
                val dismissed = event.actionMasked == MotionEvent.ACTION_UP && (
                    banner.translationY < -threshold ||
                        (dy < -dp(4).toFloat() && velocityY < -flingThreshold)
                    )
                if (dismissed) {
                    dismissedContent = currentContent
                    bannerShown = false
                    banner.animate().cancel()
                    banner.animate()
                        .translationY(bannerHiddenOffset())
                        .setDuration(150L)
                        .endActionCompat { if (!bannerShown) banner.visibility = View.INVISIBLE }
                        .start()
                } else {
                    banner.animate().cancel()
                    banner.animate().translationY(0f).setDuration(150L).start()
                }
                return true
            }
        }
        return false
    }

    private fun updateBannerContent(content: String?) {
        if (content == currentContent) return
        currentContent = content
        if (content == null) {
            dismissedContent = null
            hideBanner()
            return
        }
        if (banner.text.toString() != content) banner.text = content
        if (dismissedContent != null && dismissedContent != content) {
            dismissedContent = null
        }
        if (dismissedContent == content) return
        showBanner()
    }

    private fun showBanner() {
        if (bannerShown) return
        bannerShown = true
        banner.animate().cancel()
        banner.visibility = View.VISIBLE
        banner.translationY = bannerHiddenOffset()
        banner.post {
            if (!bannerShown) return@post
            banner.animate().cancel()
            banner.visibility = View.VISIBLE
            banner.translationY = bannerHiddenOffset()
            banner.animate()
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun hideBanner() {
        if (!bannerShown && banner.visibility != View.VISIBLE) return
        bannerShown = false
        banner.animate().cancel()
        banner.animate()
            .translationY(bannerHiddenOffset())
            .setDuration(180L)
            .endActionCompat { if (!bannerShown) banner.visibility = View.INVISIBLE }
            .start()
    }

    private fun bannerHiddenOffset(): Float {
        val lp = banner.layoutParams as LayoutParams
        val height = if (banner.height > 0) banner.height else dp(64)
        return -(height + lp.topMargin + dp(8)).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun accentColor(): Int = PALETTE_ACCENTS[paletteIndex]

    private inner class DigitView(context: Context) : View(context) {
        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            val shape = shape ?: return
            if (hour < 0 || minute < 0) return
            val glass = paletteIndex == PALETTE_NAMES.lastIndex
            val moving = digits.draw(canvas, shape, accentColor(), glass, stacked, SystemClock.uptimeMillis())
            if (moving && active && contentVisible) {
                ViewCompat.postInvalidateOnAnimation(this)
            }
        }
    }
}
