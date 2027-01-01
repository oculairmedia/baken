package ca.oculair.baken.ui.settings

import ca.oculair.baken.ui.settings.engine.EngineEntry
import ca.oculair.baken.sharedui.resources.voice_speaker_title
import ca.oculair.baken.sharedui.resources.voice_speaker_terms
import ca.oculair.baken.sharedui.resources.voice_speaker_create
import ca.oculair.baken.sharedui.resources.voice_speaker_field
import ca.oculair.baken.sharedui.resources.voice_speaker_remove
import ca.oculair.baken.sharedui.resources.voice_speaker_save
import ca.oculair.baken.sharedui.resources.voice_speaker_sources
import ca.oculair.baken.sharedui.resources.voice_speaker_play
import ca.oculair.baken.sharedui.resources.voice_speaker_sample
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_fixed_speed
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.voice.rememberVoiceAudio
import ca.oculair.baken.ui.settings.engine.EnginePanel
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScope.SpeakingRows(store: VoiceSetupStore, panel: EnginePanel, default: String) {
    val entries = panel.entries.filter { it.presets.isNotEmpty() }
    if (entries.isEmpty()) return
    var choice by remember(store) { mutableStateOf(store.speakingEngineId) }
    val select: (String?) -> Unit = { panel.chooseSpeaker(it); choice = it }
    NoteRow(SettingsRow.Note("speaking-title", SettingsStatus(stringResource(Res.string.voice_speaker_title))))
    ActionRow("speaking-default", listOf(ActionButton("reset-speaker", default, { select(null) }, enabled = choice != null)))
    entries.forEach {
        EngineRow(it, panel, it.id == choice, select)
        if (!it.adjustableSpeed) NoteRow(SettingsRow.Note("fixed-speed", SettingsStatus(stringResource(Res.string.voice_fixed_speed))))
        SpeakerCredits(it)
        if (!it.installed) DownloadAccess(store, it)
        if (it.id == choice && it.installed) Presets(store, it.presets)
    }
}

@Composable
private fun SettingsScope.Presets(store: VoiceSetupStore, names: List<String>) {
    val audio = rememberVoiceAudio()
    val scope = rememberCoroutineScope()
    var preset by remember(store) { mutableStateOf(store.speakingPreset ?: names.first()) }
    ActionRow("speaker-presets", names.map { name ->
        ActionButton("preset-$name", name, { store.speakingPreset = name; preset = name }, enabled = preset != name)
    })
    val sample = stringResource(Res.string.voice_speaker_sample)
    val play: () -> Unit = {
        scope.launch {
            if (audio != null) audio.openSpeech(this)?.use { speech ->
                audio.speaker().play(speech.stream(VoiceText(sample))) {}
            }
        }
    }
    ActionRow("speaker-preview", listOf(ActionButton("preview", stringResource(Res.string.voice_speaker_play, preset), play)))
}

@Composable
private fun SettingsScope.DownloadAccess(store: VoiceSetupStore, entry: EngineEntry) {
    val browser = LocalUriHandler.current
    var value by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(store.hasDownloadToken) }
    ActionRow("model-links", listOf(
        ActionButton("terms", stringResource(Res.string.voice_speaker_terms), { browser.openUri(entry.details.getValue("terms")) }),
        ActionButton("token", stringResource(Res.string.voice_speaker_create), { browser.openUri(entry.details.getValue("token")) }),
    ))
    if (!saved) TextFieldRow(SettingsRow.Text("hf", stringResource(Res.string.voice_speaker_field), secret = true), value) { value = it }
    val save = {
        store.saveDownloadToken(value)
        value = ""
        saved = store.hasDownloadToken
    }
    val label = if (saved) stringResource(Res.string.voice_speaker_remove) else stringResource(Res.string.voice_speaker_save)
    ActionRow("token-access", listOf(ActionButton("save-token", label, save, enabled = store.keepsApiKey && (saved || value.isNotBlank()))))
}

@Composable
private fun SettingsScope.SpeakerCredits(entry: EngineEntry) {
    val browser = LocalUriHandler.current
    NoteRow(SettingsRow.Note("voice-credits", SettingsStatus(entry.details.getValue("credits"))))
    ActionRow("voice-license", listOf(
        ActionButton("license", entry.license, { browser.openUri(entry.details.getValue("license")) }),
        ActionButton("credits", stringResource(Res.string.voice_speaker_sources), { browser.openUri(entry.details.getValue("sources")) }),
    ))
}
