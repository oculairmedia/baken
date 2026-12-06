package io.ak1.drawbox.input

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Size

/** An encoded clipboard image and its original pixel size. */
class ClipboardImage(val bytes: ByteArray, val intrinsicSize: Size)

/** Binds the owning window's clipboard to a suspending image reader. Run it in the canvas scope. */
@Composable
expect fun rememberClipboardImageReader(): suspend () -> ClipboardImage?
