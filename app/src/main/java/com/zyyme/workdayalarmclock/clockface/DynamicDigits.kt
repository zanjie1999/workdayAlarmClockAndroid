package com.zyyme.workdayalarmclock.clockface

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Build
import androidx.core.graphics.PathParser
import kotlin.math.ceil
import kotlin.math.sqrt

/** 灵动数字绘制区域的几何约束（圆屏按圆计算可用宽度） */
internal class DigitShape(geometry: FaceGeometry) {
    val width = geometry.width.toFloat()
    val height = geometry.height.toFloat()
    val curved = geometry.isRound
    val cx = width / 2f
    val cy = height / 2f
    val rx = if (curved) minOf(width, height) / 2f else cx
    val ry = rx
    val top get() = if (curved) cy - ry else 0f
    val bottom get() = if (curved) cy + ry else height

    private fun halfWidth(y: Float): Float {
        if (y < top || y > bottom) return 0f
        if (!curved) return cx
        if (ry <= 0f) return 0f
        val v = (y - cy) / ry
        return rx * sqrt((1f - v * v).coerceAtLeast(0f))
    }

    fun bandWidth(top: Float, bottom: Float): Int =
        ((minOf(halfWidth(top), halfWidth(bottom))) * 2f).toInt().coerceAtLeast(0)
}

/** Proportional, overlapping figures. The outlines share a 380-unit cap height. */
internal class DynamicDigits {
    private companion object {
        const val COLON_GAP = 20f
        const val ROW_CENTER = 214f
        const val DESIGN_WIDTH = 516f
        const val INNER_EDGE = ROW_CENTER - 6f
        const val OUTER_EDGE = 284f
        // 液态玻璃内外发光晕边：30 层线性过渡
        const val GLASS_HALO_LAYERS = 30
        const val GLASS_HALO_OUTER = 16f
        const val GLASS_HALO_INNER = 5f
        const val GLASS_HALO_ALPHA_OUTER = 1f
        const val GLASS_HALO_ALPHA_INNER = 5f
        // 玻璃字形预渲染位图：1 设计单位 = 1 像素，四周留出晕边余量
        const val GLASS_BAKE_SCALE = 1.5f
        const val GLASS_PAD = 20f
        const val GLASS_DOT_RADIUS = 46f
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val transform = Matrix()
    private val tens = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val ones = Path().apply { fillType = Path.FillType.EVEN_ODD }
    // Cancel the slant already present in the outlines, especially the stems of 1 and 4.
    private val slants = floatArrayOf(1.5f, 3.9f, 0f, 0f, 2.5f, 1.8f, 0f, 0f, 1f, 0f)
    private val widths = floatArrayOf(287f, 179f, 268f, 270f, 292f, 270f, 285f, 253f, 281f, 285f)
    private val glyphs = arrayOf(
        outline("""M150 1 C241 1 290 66 287 187 C284 308 232 378 137 378
            C44 378 -3 307 0 188 C4 68 56 1 150 1 Z
            M148 72 C104 72 91 117 88 188 C86 260 98 307 139 307
            C181 307 197 265 199 188 C201 114 189 72 148 72 Z"""),
        outline("""M19 51 L78 15 C93 6 103 3 121 3 C162 3 181 22 179 57
            L160 336 C158 365 142 380 115 380 C85 380 69 361 71 332
            L88 88 L53 110 C32 123 10 115 3 98 C-4 82 2 61 19 51 Z"""),
        outline("""M15 91 C25 39 78 1 143 1 C220 1 268 42 268 107
            C268 155 241 189 185 232 L94 303 L230 300 C254 300 267 314 267 336
            C267 358 252 373 228 373 L49 376 C17 376 0 358 0 331
            C0 308 11 289 35 269 L146 174 C172 152 181 134 181 113
            C181 87 163 70 137 70 C112 70 98 83 86 106 C75 126 58 133 38 127
            C21 122 12 108 15 91 Z"""),
        outline("""M8 65 C24 25 72 1 130 1 C206 1 253 37 253 99
            C253 134 236 161 204 178 C247 192 270 224 270 268
            C270 337 215 378 130 378 C65 378 19 351 3 308
            C-6 284 5 260 27 254 C47 248 63 257 77 275
            C93 297 105 307 131 307 C161 307 180 290 180 262
            C180 232 161 216 121 218 C94 220 80 209 80 185
            C80 165 94 153 119 153 C152 153 168 137 168 111
            C168 84 153 69 127 69 C103 69 89 81 77 104
            C65 127 49 134 27 128 C6 122 -5 95 8 65 Z"""),
        outline("""M165 22 C178 6 195 1 217 1 C249 1 267 19 265 54
            L255 224 C280 224 292 236 292 258 C292 280 277 293 252 294
            L250 335 C248 362 232 378 205 378 C178 378 163 361 165 334
            L167 295 L46 297 C16 297 0 281 0 254 C0 237 5 223 18 206 Z
            M178 107 L90 226 L171 225 Z"""),
        outline("""M10 54 C11 24 30 6 61 6 L218 3 C243 3 256 16 256 38
            C256 60 242 74 218 74 L89 76 L84 155 C104 136 129 128 156 128
            C224 128 270 176 270 246 C270 327 214 378 131 378
            C68 378 18 353 4 311 C-5 284 9 261 35 258 C54 255 67 263 81 281
            C96 301 109 309 131 309 C163 309 183 286 183 251
            C183 215 162 194 132 194 C112 194 99 204 85 217
            C72 229 59 234 41 233 C16 232 1 216 2 190 Z"""),
        outline("""M84 176 C103 145 134 128 179 128 C240 128 285 176 285 246
            C285 325 228 378 148 378 C53 378 0 303 0 171
            C0 60 55 0 147 0 C200 0 249 28 255 66
            C259 91 244 108 220 108 C203 108 192 101 178 88
            C166 77 156 71 140 71 C100 71 83 106 84 176 Z
            M151 194 C121 194 102 216 102 249 C102 284 122 308 151 308
            C181 308 200 286 200 252 C200 217 181 194 151 194 Z"""),
        outline("""M37 5 L199 2 C233 2 253 21 253 51 C253 70 247 86 237 109
            L132 346 C123 369 109 376 90 376 C57 376 40 351 55 317
            L163 75 L36 77 C12 77 0 63 0 40 C0 19 13 5 37 5 Z"""),
        outline("""M139 378 C54 378 0 338 0 272 C0 228 25 195 64 180
            C34 164 18 139 18 104 C18 41 70 1 147 1 C223 1 270 39 270 98
            C270 133 253 160 220 177 C261 192 281 224 281 265
            C281 334 223 378 139 378 Z
            M145 65 C118 65 99 83 99 109 C99 135 116 152 143 152
            C169 152 187 134 187 108 C187 82 171 65 145 65 Z
            M142 214 C111 214 89 234 89 263 C89 293 109 311 140 311
            C171 311 193 291 193 262 C193 233 173 214 142 214 Z"""),
        Path()
    ).also { it[6].transform(Matrix().apply { setRotate(180f, 142.5f, 189f) }, it[9]) }

    private fun outline(data: String) = PathParser.createPathFromPathData(data)!!.apply {
        fillType = Path.FillType.EVEN_ODD
    }

    private val topDot = LinearGradient(-46f, 0f, 46f, 0f,
        intArrayOf(0xCCC7C7C9.toInt(), 0xCCBFBFC1.toInt(), 0xCCC4D9F0.toInt()), null, Shader.TileMode.CLAMP)
    private val bottomDot = LinearGradient(-46f, -9f, 46f, 9f,
        intArrayOf(0xCCD5E7FC.toInt(), 0xCCCBCBCF.toInt(), 0xCCC7D8ED.toInt()), null, Shader.TileMode.CLAMP)
    private val screenBlend = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    private val hsv = FloatArray(3)

    // 液态玻璃：白色半透明渐变填充 + 细密柔光晕边 + 边缘高光（无真实背景模糊）
    private val glassFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(0f, -190f, 0f, 190f,
            intArrayOf(0x99FFFFFF.toInt(), 0x4DFFFFFF, 0x24FFFFFF),
            floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
    }
    private val glassRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.7f
        strokeJoin = Paint.Join.ROUND
        shader = LinearGradient(0f, -190f, 0f, 190f,
            intArrayOf(0xF2FFFFFF.toInt(), 0x66FFFFFF, 0xBFFFFFFF.toInt()),
            floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
    }
    private val glassHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val glassTopDot = LinearGradient(-46f, 0f, 46f, 0f,
        intArrayOf(0xB3FFFFFF.toInt(), 0x59FFFFFF, 0x80FFFFFF.toInt()), null, Shader.TileMode.CLAMP)
    private val glassBottomDot = LinearGradient(-46f, -9f, 46f, 9f,
        intArrayOf(0x99FFFFFF.toInt(), 0x59FFFFFF, 0x80FFFFFF.toInt()), null, Shader.TileMode.CLAMP)
    private val glassDotRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.5f
        color = 0xCCFFFFFF.toInt()
    }
    // 玻璃效果首次使用时烘焙成位图，之后每帧只做位图叠加
    private val glyphBitmaps = arrayOfNulls<Bitmap>(10)
    private val dotBitmaps = arrayOfNulls<Bitmap>(2)
    private var glassCacheReady = false
    private val glassMatrix = Matrix()
    private val glassBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val roll = DynamicDigitRoll()

    private fun span(index: Int, progress: Float): Float {
        val slot = roll.slots[index]
        val target = widths[slot.number]
        if (progress == 1f || !slot.changed) return target
        val from = widths[slot.previous]
        return from + (target - from) * progress
    }

    // Keep the overlap proportional to the narrower figure, especially for 1.
    private fun pairWidth(first: Float, second: Float) = first + second - .23f * minOf(first, second)

    fun setTime(hour: Int, minute: Int, now: Long, animate: Boolean) =
        roll.setTime(hour, minute, now, animate)

    /** Returns true only while the view needs another animation frame. */
    fun draw(canvas: Canvas, shape: DigitShape, accent: Int, glass: Boolean, stacked: Boolean, now: Long): Boolean {
        val bottom = shape.bottom
        val height = bottom - shape.top
        if (height <= 0f) return false
        val progress = roll.layoutProgress(now)
        val h1 = span(0, progress)
        val h2 = span(1, progress)
        val m1 = span(2, progress)
        val m2 = span(3, progress)
        // 横屏小时不补前导 0：1:03 而不是 01:03
        val singleHour = !stacked && roll.slots[0].number == 0
        val hours = if (singleHour) h2 else pairWidth(h1, h2)
        val minutes = pairWidth(m1, m2)
        // 横屏按当前实际数字宽度算缩放（例如 2:55 只有 3 个数字，不再按 4 位预留宽度），
        // 竖屏仍用固定设计宽度，避免窄数字时整块放大
        val width = if (stacked) DESIGN_WIDTH else hours + COLON_GAP + minutes
        val cap = if (stacked) 380f + 2 * ROW_CENTER else 380f
        val center = shape.top + height / 2f
        val limit = if (shape.curved) .5f else if (stacked) .82f else .72f
        val band = minOf(height * limit, shape.width * .92f * cap / width)
        val safeWidth = shape.bandWidth(center - band / 2, center + band / 2) * .96f
        val scale = minOf(band / cap, safeWidth / width)
        if (scale <= 0f) return false
        canvas.save()
        canvas.clipRect(0f, shape.top, shape.width, bottom)
        canvas.translate(shape.cx, center)
        canvas.scale(scale, scale)
        val offset = roll.offset(now, stacked)
        Color.colorToHSV(accent, hsv)
        val hue = hsv[0]
        val saturation = hsv[1]
        val brightness = hsv[2]
        hsv[0] = (hue + 3.5f) % 360f
        hsv[1] = (saturation + .215f).coerceAtMost(1f)
        hsv[2] *= .778f
        val dark = Color.HSVToColor(hsv)
        hsv[0] = (hue + 349.6f) % 360f
        hsv[1] = saturation * .954f
        hsv[2] = (brightness + .051f).coerceAtMost(1f)
        val highlight = Color.HSVToColor(hsv)
        // Center each row in portrait, or the entire string including the colon in landscape.
        val colon = (hours - minutes) / 2f
        val hourEnd = if (stacked) hours / 2f else colon - COLON_GAP / 2f
        val minuteStart = if (stacked) -minutes / 2f else colon + COLON_GAP / 2f
        if (glass) ensureGlassCache()
        if (singleHour) {
            single(canvas, 1, hourEnd - h2 / 2f, offset, accent, glass)
        } else {
            pair(canvas, 0, hourEnd - hours + h1 / 2f, hourEnd - h2 / 2f, offset, stacked, dark, accent, highlight, glass)
        }
        pair(canvas, 2, minuteStart + m1 / 2f, minuteStart + minutes - m2 / 2f, offset, stacked, dark, accent, highlight, glass)
        if (!stacked) {
            if (glass) {
                drawGlassDotBitmap(canvas, colon - 3f, -87f, 0)
                drawGlassDotBitmap(canvas, colon + 3f, 86f, 1)
            } else {
                dot(canvas, colon - 3f, -87f, topDot)
                dot(canvas, colon + 3f, 86f, bottomDot)
            }
        }
        canvas.restore()
        return roll.isMoving(now)
    }

    /** 横屏 0~9 点只画小时个位，不带前导 0 */
    private fun single(canvas: Canvas, index: Int, x: Float, offset: Float, light: Int, glass: Boolean) {
        canvas.save()
        canvas.translate(x, 0f)
        canvas.clipRect(-2 * DESIGN_WIDTH, -OUTER_EDGE, 2 * DESIGN_WIDTH, OUTER_EDGE)
        if (glass) {
            drawGlassColumn(canvas, index, 0f, offset)
        } else {
            column(ones, roll.slots[index], 0f, offset)
            paint.color = light
            canvas.drawPath(ones, paint)
        }
        canvas.restore()
    }

    private fun pair(canvas: Canvas, index: Int, tensX: Float, onesX: Float, offset: Float,
                     stacked: Boolean, dark: Int, light: Int, highlight: Int, glass: Boolean) {
        canvas.save()
        if (stacked) canvas.translate(0f, if (index == 0) -ROW_CENTER else ROW_CENTER)
        // Keep each roller inside its own row, away from the other row and lyrics.
        val top = if (stacked && index == 2) -INNER_EDGE else -OUTER_EDGE
        val bottom = if (stacked && index == 0) INNER_EDGE else OUTER_EDGE
        canvas.clipRect(-2 * DESIGN_WIDTH, top, 2 * DESIGN_WIDTH, bottom)
        if (glass) {
            drawGlassColumn(canvas, index, tensX, offset)
            drawGlassColumn(canvas, index + 1, onesX, offset)
            canvas.restore()
            return
        }
        column(tens, roll.slots[index], tensX, offset)
        column(ones, roll.slots[index + 1], onesX, offset)
        paint.color = dark
        canvas.drawPath(tens, paint)
        paint.color = light
        if (Build.VERSION.SDK_INT < 18) paint.xfermode = screenBlend
        canvas.drawPath(ones, paint)
        paint.xfermode = null
        // Both paths include their rotation and rolling offsets, so the overlap travels too.
        if (Build.VERSION.SDK_INT >= 18) {
            canvas.clipPath(tens)
            paint.color = highlight
            canvas.drawPath(ones, paint)
        }
        canvas.restore()
    }

    private fun drawGlassPath(canvas: Canvas, path: Path) {
        // 由外到内 30 层（密度 ×10）细描边叠加，宽度与透明度线性均匀过渡
        for (i in 0 until GLASS_HALO_LAYERS) {
            val t = i / (GLASS_HALO_LAYERS - 1f)
            glassHalo.strokeWidth = GLASS_HALO_OUTER + (GLASS_HALO_INNER - GLASS_HALO_OUTER) * t
            val alpha = (GLASS_HALO_ALPHA_OUTER + (GLASS_HALO_ALPHA_INNER - GLASS_HALO_ALPHA_OUTER) * t).toInt()
            glassHalo.color = (alpha shl 24) or 0x00FFFFFF
            canvas.drawPath(path, glassHalo)
        }
        canvas.drawPath(path, glassFill)
        canvas.drawPath(path, glassRim)
    }

    private fun column(path: Path, slot: DynamicDigitRoll.Slot, x: Float, offset: Float) {
        path.rewind()
        val dy = if (slot.changed) offset else 0f
        if (dy > 0f) addGlyph(path, slot.previous, slot.previousAngle, x, dy - DynamicDigitRoll.TRAVEL)
        addGlyph(path, slot.number, slot.angle, x, dy)
    }

    private fun addGlyph(path: Path, number: Int, angle: Float, x: Float, y: Float) {
        transform.setTranslate(-widths[number] / 2f, -190f)
        transform.postRotate(angle - slants[number])
        transform.postTranslate(x, y)
        path.addPath(glyphs[number], transform)
    }

    private fun ensureGlassCache() {
        if (glassCacheReady) return
        glassCacheReady = true
        val s = GLASS_BAKE_SCALE
        val scratch = Matrix()
        for (number in 0..9) {
            val w = widths[number]
            val bitmap = Bitmap.createBitmap(
                ceil((w + GLASS_PAD * 2) * s).toInt(),
                ceil((380f + GLASS_PAD * 2) * s).toInt(),
                Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(s, s)
            canvas.translate(GLASS_PAD + w / 2f, GLASS_PAD + 190f)
            scratch.setTranslate(-w / 2f, -190f)
            val path = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addPath(glyphs[number], scratch)
            }
            drawGlassPath(canvas, path)
            glyphBitmaps[number] = bitmap
        }
        val d = GLASS_DOT_RADIUS
        val size = ceil((d * 2 + GLASS_PAD * 2) * s).toInt()
        val gradients = arrayOf(glassTopDot, glassBottomDot)
        for (i in gradients.indices) {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(s, s)
            canvas.translate(GLASS_PAD + d, GLASS_PAD + d)
            drawGlassDot(canvas, gradients[i])
            dotBitmaps[i] = bitmap
        }
    }

    /** 单个数字柱：滚动时的旧数字和新数字各自独立叠加上去 */
    private fun drawGlassColumn(canvas: Canvas, index: Int, x: Float, offset: Float) {
        val slot = roll.slots[index]
        val dy = if (slot.changed) offset else 0f
        if (dy > 0f) drawGlassGlyph(canvas, slot.previous, slot.previousAngle, x, dy - DynamicDigitRoll.TRAVEL)
        drawGlassGlyph(canvas, slot.number, slot.angle, x, dy)
    }

    private fun drawGlassGlyph(canvas: Canvas, number: Int, angle: Float, x: Float, y: Float) {
        val bitmap = glyphBitmaps[number] ?: return
        val s = GLASS_BAKE_SCALE
        glassMatrix.setTranslate(-(GLASS_PAD + widths[number] / 2f) * s, -(GLASS_PAD + 190f) * s)
        glassMatrix.postScale(1f / s, 1f / s)
        glassMatrix.postRotate(angle - slants[number])
        glassMatrix.postTranslate(x, y)
        canvas.drawBitmap(bitmap, glassMatrix, glassBitmapPaint)
    }

    private fun drawGlassDotBitmap(canvas: Canvas, x: Float, y: Float, which: Int) {
        val bitmap = dotBitmaps[which] ?: return
        val s = GLASS_BAKE_SCALE
        val center = (GLASS_PAD + GLASS_DOT_RADIUS) * s
        glassMatrix.setTranslate(-center, -center)
        glassMatrix.postScale(1f / s, 1f / s)
        glassMatrix.postTranslate(x, y)
        canvas.drawBitmap(bitmap, glassMatrix, glassBitmapPaint)
    }

    private fun drawGlassDot(canvas: Canvas, gradient: Shader) {
        // 与数字一致的细密晕边，圆点也有内外柔光（仅在烘焙位图时调用）
        for (i in 0 until GLASS_HALO_LAYERS) {
            val t = i / (GLASS_HALO_LAYERS - 1f)
            glassHalo.strokeWidth = GLASS_HALO_OUTER + (GLASS_HALO_INNER - GLASS_HALO_OUTER) * t
            val alpha = (GLASS_HALO_ALPHA_OUTER + (GLASS_HALO_ALPHA_INNER - GLASS_HALO_ALPHA_OUTER) * t).toInt()
            glassHalo.color = (alpha shl 24) or 0x00FFFFFF
            canvas.drawCircle(0f, 0f, GLASS_DOT_RADIUS, glassHalo)
        }
        paint.shader = gradient
        canvas.drawCircle(0f, 0f, GLASS_DOT_RADIUS, paint)
        paint.shader = null
        canvas.drawCircle(0f, 0f, GLASS_DOT_RADIUS, glassDotRim)
    }

    private fun dot(canvas: Canvas, x: Float, y: Float, gradient: Shader) {
        canvas.save()
        canvas.translate(x, y)
        paint.shader = gradient
        canvas.drawCircle(0f, 0f, 46f, paint)
        paint.shader = null
        canvas.restore()
    }
}
