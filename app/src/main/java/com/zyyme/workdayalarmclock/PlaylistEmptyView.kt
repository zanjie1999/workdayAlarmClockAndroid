package com.zyyme.workdayalarmclock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** 播放列表为空时显示的访问地址二维码，三处播放列表共用 */
class PlaylistEmptyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    companion object {
        private const val TAG = "PlaylistEmptyView"
        private const val EMPTY_TEXT = "没有待播歌曲"
        private const val QR_SIZE_DP = 160
    }

    private val qrView: ImageView
    private val textView: TextView
    private var lastQrUrl: String? = null
    private var lastQrSize = 0
    private var currentHint: String? = null

    private val connectivityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            setQrVisible(visibility == View.VISIBLE, currentHint)
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        View.inflate(context, R.layout.view_playlist_empty, this)
        qrView = findViewById(R.id.iv_playlist_empty_qr)
        textView = findViewById(R.id.tv_playlist_empty_text)
        visibility = View.GONE
    }

    fun setHintColor(color: Int) {
        textView.setTextColor(color)
    }

    /** 播放列表为空时显示二维码、实时访问地址和空列表提示，否则隐藏 */
    fun setEmptyVisible(visible: Boolean) = setQrVisible(visible, EMPTY_TEXT)

    fun setQrVisible(visible: Boolean, hint: String? = null) {
        currentHint = hint
        if (!visible) {
            if (visibility != View.GONE) visibility = View.GONE
            return
        }
        val url = MeService.consoleHostUrl()
        val text = if (hint.isNullOrEmpty()) url else "$url\n$hint"
        if (textView.text.toString() != text) textView.text = text
        val size = (QR_SIZE_DP * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        if (url != lastQrUrl || size != lastQrSize) {
            qrView.setImageBitmap(createQrBitmap(url, size))
            lastQrUrl = url
            lastQrSize = size
        }
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        try {
            context.registerReceiver(
                connectivityReceiver,
                IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
            )
        } catch (e: Exception) {
            Log.w(TAG, "注册网络变化监听失败", e)
        }
    }

    override fun onDetachedFromWindow() {
        try {
            context.unregisterReceiver(connectivityReceiver)
        } catch (e: Exception) {
        }
        super.onDetachedFromWindow()
    }

    private fun createQrBitmap(content: String, sizePx: Int): Bitmap? {
        return try {
            val hints = HashMap<EncodeHintType, Any>()
            hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.L
            hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
            hints[EncodeHintType.MARGIN] = 2
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    pixels[row + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            bitmap
        } catch (e: Exception) {
            Log.w(TAG, "二维码生成失败", e)
            null
        }
    }
}
