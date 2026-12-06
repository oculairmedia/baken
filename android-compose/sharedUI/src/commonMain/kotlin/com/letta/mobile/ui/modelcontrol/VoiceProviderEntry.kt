package com.letta.mobile.ui.modelcontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.letta.mobile.data.voice.host.client.HostVoiceState
import com.letta.mobile.ui.chat.voice.LocalVoiceProviderPage
import com.letta.mobile.ui.chat.voice.LocalVoiceSetup
import com.letta.mobile.ui.icons.LettaIcons
import com.letta.mobile.ui.providers.icons.ProviderIdentity
import kotlinx.coroutines.flow.MutableStateFlow

/** The Voice entry's id: its card's test tag suffix and its icon's. */
internal const val VOICE_PROVIDER_ID = "voice"

/** The speech server as a provider, connected when a host or device server is in force. */
internal class VoiceProviderEntry(val baseUrl: String?) {
    val connected: Boolean get() = baseUrl != null
    val identity: ProviderIdentity get() = ProviderIdentity(VOICE_PROVIDER_ID, ModelControlStrings.VOICE, glyph = LettaIcons.Mic)
    val description: String get() = baseUrl ?: ModelControlStrings.VOICE_DESCRIPTION
}

/** The Voice entry where the shell provides voice setup; reading the host sends no audio or text. */
@Composable
internal fun rememberVoiceProviderEntry(): VoiceProviderEntry? {
    val access = LocalVoiceSetup.current ?: return null
    if (LocalVoiceProviderPage.current == null) return null
    val stored by access.store.setup.collectAsState()
    val noHost = remember { MutableStateFlow(HostVoiceState()) }
    val shared = access.shared
    val host by (shared?.state ?: noHost).collectAsState()
    LaunchedEffect(shared) { shared?.refresh() }
    val baseUrl = if (host.configured && !stored.prefersDevice) host.status?.baseUrl else stored.endpoint.baseUrl?.value
    return remember(baseUrl) { VoiceProviderEntry(baseUrl) }
}
