package com.zyyme.workdayalarmclock

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * 后台下载唱片封面并解码成 Bitmap。
 * 只负责网络和解码，不能在主线程调用。
 */
object SongCoverLoader {
    private const val UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1"

    fun load(url: String, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bytes = try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                UnsafeHttps.configure(connection)
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", UA)
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) return null
                connection.inputStream.use { it.readBytes() }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
        }
        return try {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (decoded == null) null else fitWithin(decoded, maxWidth, maxHeight)
        } catch (_: Exception) {
            null
        }
    }

    private fun fitWithin(bitmap: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        if (maxWidth <= 0 || maxHeight <= 0) return bitmap
        val width = bitmap.width
        val height = bitmap.height
        if (width <= maxWidth && height <= maxHeight) return bitmap
        val scale = minOf(maxWidth.toFloat() / width, maxHeight.toFloat() / height)
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
            if (scaled !== bitmap) bitmap.recycle()
            scaled
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun sampleSize(sourceWidth: Int, sourceHeight: Int, width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (sourceWidth / (sample * 2) >= width && sourceHeight / (sample * 2) >= height) {
            sample *= 2
        }
        return sample
    }
}
