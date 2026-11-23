package com.letta.mobile.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

/**
 * Classpath path of the app icon. The build copies it from the brand source (`brand.icon.png` in
 * branding/brand.properties) into the desktop resources, so the window and the installer show the
 * same icon.
 */
internal const val BRAND_WINDOW_ICON_RESOURCE = "brand/app-icon.png"

/**
 * The app icon for a window's title bar and taskbar entry. Without one the OS shows Compose's
 * default icon. Null only when the resource is missing (a build that skipped the brand copy).
 */
@Composable
internal fun rememberBrandWindowIcon(): Painter? = remember { loadBrandWindowIcon() }

internal fun loadBrandWindowIcon(): Painter? {
    val bytes = Thread.currentThread().contextClassLoader
        ?.getResourceAsStream(BRAND_WINDOW_ICON_RESOURCE)
        ?.use { it.readBytes() }
        ?: return null
    return BitmapPainter(Image.makeFromEncoded(bytes).toComposeImageBitmap())
}
