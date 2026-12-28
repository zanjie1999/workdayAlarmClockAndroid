package com.zyyme.workdayalarmclock

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.view.ViewCompat

/**
 * 浮窗卡片的通用绘制标准：Clock 的播放控件、倒计时，以及以后新增的小功能都按这里来。
 *
 * - 只有"手表级小屏 + 长短边不超过 4:3"才铺满整屏，其余都是方形卡片；
 * - 方形边长 = min(屏幕短边 × 0.88, 340dp)，圆屏再按圆遮罩直径收一下；
 * - 圆屏把圆形遮罩挂在整屏 overlay 上，卡片透明并裁成圆；非圆屏用 bg_player_panel 圆角暗底；
 * - 圆屏圆心固定在 (W/2, W/2)，圆切屏只在底部被裁掉。
 */
object OverlayPanelSpec {
    /** 浮窗方形边长理想值（dp） */
    const val IDEAL_DP = 340f
    /** 浮窗边长相对屏幕短边的最大占比 */
    const val SIDE_RATIO = 0.88f
    /** 短边不超过这个 dp 才算"小屏"（手表级，含 240） */
    const val TINY_DP = 240f
    /** 长边/短边不超过这个比例（4:3）才算"比例够正"，够正的小屏才铺满 */
    const val FULLSCREEN_MAX_ASPECT = 4f / 3f

    /** 与 bg_player_panel 一致的暗底颜色 */
    private const val MASK_COLOR = 0x99000000.toInt()

    data class Metrics(
        val shortSidePx: Int,
        val tinyScreen: Boolean,
        val fullScreen: Boolean,
        val roundDiameter: Int,
        val panelWidth: Int,
        val panelHeight: Int
    )

    /** 按当前屏幕尺寸算出标准浮窗的几何参数，长宽比按分辨率算，与物理朝向无关 */
    fun measure(contentWidth: Int, contentHeight: Int, density: Float, isRoundScreen: Boolean): Metrics {
        val shortSidePx = minOf(contentWidth, contentHeight)
        val longSidePx = maxOf(contentWidth, contentHeight)
        val shortSideDp = shortSidePx / density
        val longByShort = longSidePx.toFloat() / shortSidePx
        val tinyScreen = shortSideDp <= TINY_DP
        val fullScreen = tinyScreen && longByShort <= FULLSCREEN_MAX_ASPECT
        // 圆切屏在系统里是 W×H（H<W）的长方形，只是底部被切掉，圆本身不变
        val roundDiameter = if (isRoundScreen) (contentWidth * SIDE_RATIO).toInt().coerceAtLeast(0) else 0
        val panelWidth: Int
        val panelHeight: Int
        if (fullScreen) {
            panelWidth = contentWidth
            panelHeight = contentHeight
        } else if (tinyScreen) {
            // 小屏但比例很偏（长条屏）：方形边长吃满短边，不拉成矩形
            panelWidth = shortSidePx
            panelHeight = shortSidePx
        } else {
            val sideDp = minOf(shortSideDp * SIDE_RATIO, IDEAL_DP)
            panelWidth = (sideDp * density).toInt().coerceAtMost(shortSidePx)
            panelHeight = panelWidth
        }
        val finalWidth = if (isRoundScreen && !tinyScreen) panelWidth.coerceAtMost(roundDiameter) else panelWidth
        val finalHeight = if (isRoundScreen && !tinyScreen) panelHeight.coerceAtMost(roundDiameter) else panelHeight
        return Metrics(shortSidePx, tinyScreen, fullScreen, roundDiameter, finalWidth, finalHeight)
    }

    /** 单卡片浮窗的位置：圆屏圆心对齐 (W/2, W/2)，圆切屏底部按屏幕高度裁掉 */
    data class Placement(val width: Int, val height: Int, val gravity: Int, val topMargin: Int)

    fun placeCard(m: Metrics, contentWidth: Int, contentHeight: Int, isRoundScreen: Boolean): Placement {
        if (isRoundScreen) {
            if (m.tinyScreen) {
                return Placement(contentWidth, contentHeight, Gravity.CENTER, 0)
            }
            val top = ((contentWidth - m.roundDiameter) / 2f).toInt()
            val maxHeight = (contentHeight - top).coerceAtLeast(0)
            return Placement(
                m.roundDiameter,
                minOf(m.roundDiameter, maxHeight),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                top
            )
        }
        return Placement(m.panelWidth, m.panelHeight, Gravity.CENTER, 0)
    }

    /** 圆屏遮罩直径：小屏铺满时等于整屏宽度，否则等于圆形卡片直径 */
    fun maskDiameter(m: Metrics, contentWidth: Int): Float =
        if (m.tinyScreen) contentWidth.toFloat() else (contentWidth * SIDE_RATIO)

    /** 应用卡片背景：圆屏挂圆形遮罩到整屏 overlay、卡片透明并裁圆；非圆屏圆角矩形 */
    fun applyBackground(
        overlay: View,
        card: View,
        mask: CircleMaskDrawable,
        contentWidth: Int,
        isRoundScreen: Boolean,
        tinyScreen: Boolean,
        fullScreen: Boolean
    ) {
        if (isRoundScreen) {
            mask.setCircle(
                if (tinyScreen) contentWidth.toFloat() else (contentWidth * SIDE_RATIO),
                contentWidth / 2f
            )
            ViewCompat.setBackground(overlay, mask)
            ViewCompat.setBackground(card, null)
            // 非全屏圆屏：内容和圆遮罩对齐，裁成圆，滚动时不会超出圆外
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (!tinyScreen) {
                    card.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            // 圆切屏时卡片高度比宽度小，圆的直径仍按宽度算，底部由卡片边界裁掉
                            outline.setOval(0, 0, view.width, view.width)
                        }
                    }
                    card.clipToOutline = true
                } else {
                    card.clipToOutline = false
                }
            }
        } else if (fullScreen) {
            // 非圆小屏全屏：整块无圆角遮罩铺满屏幕，卡片透明
            ViewCompat.setBackground(overlay, ColorDrawable(MASK_COLOR))
            ViewCompat.setBackground(card, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                card.clipToOutline = false
            }
        } else {
            ViewCompat.setBackground(overlay, null)
            card.setBackgroundResource(R.drawable.bg_player_panel)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                card.clipToOutline = false
            }
        }
    }

    /** 卡片内容边距：圆屏四角在屏幕外，上下多留一点 */
    fun horizontalPadding(m: Metrics, isRoundScreen: Boolean): Int =
        (m.panelWidth * if (isRoundScreen) 0.06f else 0.07f).toInt()

    fun verticalPadding(m: Metrics, isRoundScreen: Boolean): Int =
        (m.panelHeight * if (isRoundScreen) 0.10f else 0.03f).toInt()

    /**
     * 圆屏的圆遮罩，挂在整屏的 overlay 上，所有尺寸都取当前 activity 坐标（与物理朝向无关）：
     * 圆心固定在 (W/2, W/2)，直径由 activity 传入（非全屏 = W × 0.88，小屏全屏 = W），
     * 当前屏幕比圆矮时（圆切屏）只在当前底边被裁。用 shape=oval 会被拉成椭圆，所以自己画。
     */
    class CircleMaskDrawable(color: Int = MASK_COLOR) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        private var circleDiameter = 0f
        private var circleCenterY = 0f

        fun setCircle(diameter: Float, centerY: Float) {
            if (circleDiameter == diameter && circleCenterY == centerY) return
            circleDiameter = diameter
            circleCenterY = centerY
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            if (circleDiameter <= 0f) return
            canvas.drawCircle(bounds.exactCenterX(), circleCenterY, circleDiameter / 2f, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
