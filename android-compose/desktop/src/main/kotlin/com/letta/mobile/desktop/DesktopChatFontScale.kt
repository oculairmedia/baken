package com.letta.mobile.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.letta.mobile.data.chat.display.ChatFontScale
import com.letta.mobile.data.chat.display.ChatFontScaleStore
import com.letta.mobile.desktop.data.DesktopPreferences
import com.letta.mobile.ui.canvas.LocalWheelZoomRegions
import com.letta.mobile.ui.canvas.WheelZoomRegions
import com.letta.mobile.ui.chat.fontscale.chatFontZoomGestures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The active chat font scale, mirroring Android's `LocalChatFontScale` from
 * `designsystem`. Both use 1.0 as the unmodified scale.
 */
val LocalDesktopChatFontScale = compositionLocalOf { ChatFontScale.DEFAULT }

/**
 * Sets the chat font scale from inside the host, including the shared chat page's
 * `ChatActions.setFontScale` action. The value is clamped, snapped and persisted.
 * Outside a [DesktopChatFontScaleHost] it does nothing.
 */
val LocalDesktopChatFontScaleSetter = compositionLocalOf<(Float) -> Unit> { {} }

/**
 * Resizes chat text on Ctrl/Meta + wheel or pinch. The shared [ChatFontScaleStore] persists it.
 * The density scale stays fixed, so dp-based layouts keep their size.
 */
@Composable
internal fun DesktopChatFontScaleHost(
    store: ChatFontScaleStore = remember { ChatFontScaleStore(DesktopPreferences.store) },
    content: @Composable () -> Unit,
) {
    val requestedScale = remember { mutableFloatStateOf(store.load()) }
    val scale = ChatFontScale.snap(requestedScale.floatValue)
    LaunchedEffect(scale) {
        withContext(Dispatchers.IO) { runCatching { store.save(scale) } }
    }
    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, scale) {
        Density(density = baseDensity.density, fontScale = baseDensity.fontScale * scale)
    }
    val wheelZoomRegions = remember { WheelZoomRegions() }
    Box(Modifier.chatFontZoomGestures(wheelZoomRegions, requestedScale)) {
        CompositionLocalProvider(
            LocalDensity provides scaledDensity,
            LocalDesktopChatFontScale provides scale,
            LocalDesktopChatFontScaleSetter provides { requested -> requestedScale.floatValue = ChatFontScale.snap(requested) },
            LocalWheelZoomRegions provides wheelZoomRegions,
        ) {
            content()
        }
    }
}
