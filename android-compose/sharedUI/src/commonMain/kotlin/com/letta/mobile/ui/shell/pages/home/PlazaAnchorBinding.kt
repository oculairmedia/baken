package com.letta.mobile.ui.shell.pages.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.ui.shell.pages.home.cast.PlazaAnchorStorage
import com.letta.mobile.ui.shell.pages.home.cast.SettingsPlazaAnchorStorage

internal val LocalPlazaAnchorStorage = staticCompositionLocalOf<PlazaAnchorStorage?> { null }

/**
 * Binds the home plaza's small, device-local placement preference to [settings]. The shared Home
 * binding calls this with the host's page settings, so no host wraps its shell content for it.
 */
@Composable
internal fun ProvidePlazaAnchorStorage(settings: SecureSettingsStore, content: @Composable () -> Unit) {
    val storage = remember(settings) { SettingsPlazaAnchorStorage(settings) }
    CompositionLocalProvider(LocalPlazaAnchorStorage provides storage, content = content)
}
