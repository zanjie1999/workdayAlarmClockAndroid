package com.zyyme.workdayalarmclock

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * 圆角方形封面：用 BitmapShader 居中裁剪后只画圆角矩形区域，
 * 圆角外不落任何像素，保证是透明的（不依赖 ShapeableImageView 的 DST_OUT 清屏）。
 */
class RoundedCoverView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shaderMatrix = Matrix()
    private val drawRect = RectF()
    private var bitmap: Bitmap? = null
    private val cornerRadius = 12f * resources.displayMetrics.density

    fun setCoverBitmap(bitmap: Bitmap?) {
        if (this.bitmap === bitmap) return
        this.bitmap = bitmap
        updateShader()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateShader()
    }

    private fun updateShader() {
        val bmp = bitmap
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (bmp == null || bmp.isRecycled || viewWidth <= 0f || viewHeight <= 0f ||
            bmp.width <= 0 || bmp.height <= 0
        ) {
            bitmapPaint.shader = null
            return
        }
        val scale = maxOf(viewWidth / bmp.width, viewHeight / bmp.height)
        val dx = (viewWidth - bmp.width * scale) * 0.5f
        val dy = (viewHeight - bmp.height * scale) * 0.5f
        shaderMatrix.reset()
        shaderMatrix.setScale(scale, scale)
        shaderMatrix.postTranslate(dx, dy)
        val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(shaderMatrix)
        bitmapPaint.shader = shader
    }

    override fun onDraw(canvas: Canvas) {
        if (bitmapPaint.shader == null) return
        drawRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, bitmapPaint)
    }
}
