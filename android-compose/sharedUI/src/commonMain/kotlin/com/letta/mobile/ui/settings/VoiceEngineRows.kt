package com.letta.mobile.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letta.mobile.data.settings.SettingsOption
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsStatus
import com.letta.mobile.data.voice.duplex.DuplexEndpointUrl
import com.letta.mobile.data.voice.duplex.DuplexSetup
import com.letta.mobile.data.voice.duplex.VoiceEngineMode
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.voice_settings_duplex_url
import com.letta.mobile.sharedui.resources.voice_settings_duplex_url_help
import com.letta.mobile.sharedui.resources.voice_settings_duplex_url_invalid
import com.letta.mobile.sharedui.resources.voice_settings_engine
import com.letta.mobile.sharedui.resources.voice_settings_engine_cascade
import com.letta.mobile.sharedui.resources.voice_settings_engine_cascade_help
import com.letta.mobile.sharedui.resources.voice_settings_engine_duplex
import com.letta.mobile.sharedui.resources.voice_settings_engine_duplex_help
import com.letta.mobile.sharedui.resources.voice_settings_engine_duplex_unsupported
import com.letta.mobile.ui.chat.voice.VoiceSetupAccess
import org.jetbrains.compose.resources.stringResource

/**
 * Which voice engine voice mode uses: Cascade (the default) or Alba duplex (experimental), stored
 * at once and used from the next start; and, with Alba chosen, the Alba server's address, stored as
 * it is typed (blank returns to the default). Where this device cannot run Alba it is only a note.
 */
@Composable
internal fun SettingsScope.VoiceEngineRows(access: VoiceSetupAccess, duplex: DuplexSetup) {
    if (!access.duplexSupported) {
        NoteRow(SettingsRow.Note(VoiceSettingsKeys.ENGINE, SettingsStatus(stringResource(Res.string.voice_settings_engine_duplex_unsupported))))
        return
    }
    val options = listOf(
        SettingsOption(
            VoiceEngineMode.CASCADE.name,
            stringResource(Res.string.voice_settings_engine_cascade),
            stringResource(Res.string.voice_settings_engine_cascade_help),
        ),
        SettingsOption(
            VoiceEngineMode.ALBA_DUPLEX.name,
            stringResource(Res.string.voice_settings_engine_duplex),
            stringResource(Res.string.voice_settings_engine_duplex_help),
        ),
    )
    ChoiceRow(
        SettingsRow.Choice(
            key = VoiceSettingsKeys.ENGINE,
            title = stringResource(Res.string.voice_settings_engine),
            options = options,
            selected = duplex.mode.name,
            supporting = options.first { it.key == duplex.mode.name }.description,
            onSelect = { picked -> access.store.setEngineMode(VoiceEngineMode.valueOf(picked)) },
        ),
    )
    if (duplex.mode != VoiceEngineMode.ALBA_DUPLEX) return
    var typed by remember { mutableStateOf(duplex.url.value) }
    val invalid = stringResource(Res.string.voice_settings_duplex_url_invalid)
    val row = SettingsRow.Text(
        key = VoiceSettingsKeys.DUPLEX_URL,
        title = stringResource(Res.string.voice_settings_duplex_url),
        placeholder = DuplexEndpointUrl.DEFAULT.value,
        supporting = stringResource(Res.string.voice_settings_duplex_url_help),
        problem = { value -> if (value.isBlank() || DuplexEndpointUrl(value).valid) null else invalid },
    )
    TextFieldRow(row, typed) { value ->
        typed = value
        if (value.isBlank() || DuplexEndpointUrl(value).valid) access.store.setDuplexUrl(value)
    }
}
