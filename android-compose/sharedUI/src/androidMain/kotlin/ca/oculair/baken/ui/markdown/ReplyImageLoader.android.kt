package ca.oculair.baken.ui.markdown

import coil3.PlatformContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.request.SuccessResult

/** Reuse the app's image-only client and cap decoding independently of the preview size. */
internal actual fun replyImageLoader(context: PlatformContext): ReplyImageLoader? {
    return ReplyImageLoader { address ->
        val request = replyImageRequest(context, address)
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult
        (result?.image as? BitmapImage)?.let { BitmapPainter(it.bitmap.asImageBitmap()) }
    }
}
