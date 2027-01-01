package ca.oculair.baken.ui.markdown

import coil3.PlatformContext

/** Desktop and web intentionally expose links without loading remote content. */
internal actual fun replyImageLoader(context: PlatformContext): ReplyImageLoader? = null
