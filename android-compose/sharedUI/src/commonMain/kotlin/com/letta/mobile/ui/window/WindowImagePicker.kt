package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.launch

/** The image picker of the currently mounted native window, when the host binds one. */
internal fun interface WindowImagePicker {
    suspend fun pickImages(maxItems: Int): List<PlatformFile>?
}

internal val LocalWindowImagePicker = staticCompositionLocalOf<WindowImagePicker?> { null }

/** Asks the window's picker, or the default platform picker where no window host supplies one. */
@Composable
internal fun rememberWindowImagePicker(maxItems: Int, onPicked: (List<PlatformFile>?) -> Unit): () -> Unit {
    val windowPicker = LocalWindowImagePicker.current
    if (windowPicker == null) {
        val launcher = rememberFilePickerLauncher(
            type = FileKitType.Image,
            mode = FileKitMode.Multiple(maxItems = maxItems),
            onResult = onPicked,
        )
        return { launcher.launch() }
    }
    val scope = rememberCoroutineScope()
    val latest = rememberUpdatedState(onPicked)
    return { scope.launch { latest.value(windowPicker.pickImages(maxItems)) } }
}
