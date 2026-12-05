package com.letta.mobile.ui.modelcontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letta.mobile.data.voice.host.client.HostVoiceState
import com.letta.mobile.ui.chat.voice.LocalVoiceSetup
import com.letta.mobile.ui.chat.voice.LocalVoiceSetupPane
import com.letta.mobile.ui.icons.LettaIcons
import com.letta.mobile.ui.providers.icons.ProviderIdentity
import kotlinx.coroutines.flow.MutableStateFlow

/** The Voice entry's id: its card's test tag suffix and its icon's. */
internal const val VOICE_PROVIDER_ID = "voice"

/** Whether the Voice settings pane is open over the Providers list. */
@Stable
internal class VoicePaneState {
    var open: Boolean by mutableStateOf(false)
}

/**
 * The speech server as one more provider in the Providers list: Connected when a server is in force
 * (the host's shared one, or this device's own), under Other providers otherwise. Opening it shows
 * the Voice settings in the same pane a chat press opens when setup is missing.
 */
internal class VoiceProviderEntry(
    /** The server in force's address; null when there is none. */
    val baseUrl: String?,
    val pane: VoicePaneState,
) {
    /** Whether a speech server is in force. */
    val connected: Boolean get() = baseUrl != null

    val identity: ProviderIdentity get() = ProviderIdentity(VOICE_PROVIDER_ID, ModelControlStrings.VOICE, glyph = LettaIcons.Mic)

    /** The card's second line: the server in force, or what connecting one gives. */
    val description: String get() = baseUrl ?: ModelControlStrings.VOICE_DESCRIPTION

    fun open() {
        pane.open = true
    }
}

/**
 * The Voice entry where the shell provides voice mode's setup and its pane, else null (the web, or
 * a page shown without it). The host's shared setup is read once, a read that sends no audio or text.
 */
@Composable
internal fun rememberVoiceProviderEntry(): VoiceProviderEntry? {
    val access = LocalVoiceSetup.current ?: return null
    if (LocalVoiceSetupPane.current == null) return null
    val stored by access.store.setup.collectAsState()
    val noHost = remember { MutableStateFlow(HostVoiceState()) }
    val shared = access.shared
    val host by (shared?.state ?: noHost).collectAsState()
    LaunchedEffect(shared) { shared?.refresh() }
    val pane = remember { VoicePaneState() }
    val baseUrl = if (host.configured && !stored.prefersDevice) host.status?.baseUrl else stored.endpoint.baseUrl?.value
    return remember(baseUrl, pane) { VoiceProviderEntry(baseUrl, pane) }
}

/** The Voice settings pane while [entry] is open; closing it, saved or not, returns to the list. */
@Composable
internal fun VoiceProviderPane(entry: VoiceProviderEntry?) {
    if (entry == null || !entry.pane.open) return
    val pane = LocalVoiceSetupPane.current ?: return
    pane { entry.pane.open = false }
}
