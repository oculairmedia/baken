package ca.oculair.baken.ui.image

import androidx.compose.ui.graphics.ImageBitmap

internal expect fun decodeImageBitmap(bytes: ByteArray): ImageBitmap?
