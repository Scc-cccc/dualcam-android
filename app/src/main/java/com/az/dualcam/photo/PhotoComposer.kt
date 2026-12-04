package com.az.dualcam.photo

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlin.math.max

/** Software photo compositor: mirrors the GL preview layout into one JPEG. */
object PhotoComposer {

    // Same normalized PiP window as the GL preview (left, top, right, bottom).
    private val PIP_LEFT = 0.66f
    private val PIP_TOP = 0.035f
    private val PIP_RIGHT = 0.96f
    private val PIP_BOTTOM = 0.295f

    fun compose(main: Bitmap, sub: Bitmap?): Bitmap {
        val width = main.width
        val height = main.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        drawAspectFill(canvas, main, RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
        if (sub != null) {
            val pip = RectF(
                width * PIP_LEFT,
                height * PIP_TOP,
                width * PIP_RIGHT,
                height * PIP_BOTTOM
            )
            val radius = pip.width() * 0.10f
            val clip = Path().apply { addRoundRect(pip, radius, radius, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clip)
            drawAspectFill(canvas, sub, pip, paint)
            canvas.restore()

            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = android.graphics.Color.BLACK
                strokeWidth = max(3f, width * 0.003f)
            }
            canvas.drawRoundRect(pip, radius, radius, border)
        }
        return output
    }

    private fun drawAspectFill(canvas: Canvas, bitmap: Bitmap, dest: RectF, paint: Paint) {
        val srcWidth = bitmap.width.toFloat()
        val srcHeight = bitmap.height.toFloat()
        val scale = max(dest.width() / srcWidth, dest.height() / srcHeight)
        val visibleWidth = dest.width() / scale
        val visibleHeight = dest.height() / scale
        val srcLeft = ((srcWidth - visibleWidth) / 2f).toInt()
        val srcTop = ((srcHeight - visibleHeight) / 2f).toInt()
        val src = Rect(
            srcLeft,
            srcTop,
            (srcLeft + visibleWidth).toInt().coerceAtMost(bitmap.width),
            (srcTop + visibleHeight).toInt().coerceAtMost(bitmap.height)
        )
        canvas.drawBitmap(bitmap, src, dest, paint)
    }

    fun saveToGallery(resolver: ContentResolver, bitmap: Bitmap, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/子h哥的眼睛")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    throw IllegalStateException("JPEG 压缩失败")
                }
            } ?: throw IllegalStateException("无法打开相册输出流")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
    }
}
