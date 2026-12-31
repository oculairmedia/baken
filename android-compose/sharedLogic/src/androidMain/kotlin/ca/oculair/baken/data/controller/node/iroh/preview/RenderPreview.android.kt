package ca.oculair.baken.data.controller.node.iroh.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

internal actual fun renderPreview(bytes: ByteArray, edge: Int): Preview? = runCatching {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val width = options.outWidth
    val height = options.outHeight
    require(width.toLong() * height in 1L..40_000_000L)
    options.inJustDecodeBounds = false
    options.inSampleSize = Integer.highestOneBit(maxOf(1, maxOf(width, height) / edge))
    val input = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val ratio = minOf(1.0, edge.toDouble() / maxOf(width, height))
    val w = maxOf(1, (width * ratio).toInt())
    val h = maxOf(1, (height * ratio).toInt())
    val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    try {
        Canvas(output).apply {
            drawColor(Color.WHITE)
            drawBitmap(input, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val encoded = ByteArrayOutputStream()
        check(output.compress(Bitmap.CompressFormat.JPEG, 80, encoded))
        Preview(width, height, encoded.toByteArray())
    } finally {
        output.recycle()
        input.recycle()
    }
}.getOrNull()
