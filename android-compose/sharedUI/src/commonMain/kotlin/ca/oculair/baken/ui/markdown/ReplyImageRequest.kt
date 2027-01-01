package ca.oculair.baken.ui.markdown

import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size

private const val SIDE = 2048

/** The decoder may return a smaller original; the requested square is a ceiling, not a target. */
internal fun replyImageRequest(context: PlatformContext, address: String): ImageRequest =
    ImageRequest.Builder(context).data(address).size(SIDE, SIDE)
        .precision(Precision.INEXACT).maxBitmapSize(Size(SIDE, SIDE)).build()
