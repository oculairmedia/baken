package ca.oculair.baken.ui.settings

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
    NoteRow(SettingsRow.Note("speaking-title", SettingsStatus("Speaking")))
    ActionRow("speaking-default", listOf(ActionButton("reset-speaker", default, { select(null) }, enabled = choice != null)))
    entries.forEach {
        EngineRow(it, panel, it.id == choice, select)
        if (!it.installed) DownloadAccess(store)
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
    val play: () -> Unit = {
        scope.launch {
            if (audio != null) audio.openSpeech(this)?.use { speech ->
                audio.speaker().play(speech.stream(VoiceText("Welcome back. How can I help you?"))) {}
            }
        }
    }
    ActionRow("speaker-preview", listOf(ActionButton("preview", "Play $preset", play)))
}

@Composable
private fun SettingsScope.DownloadAccess(store: VoiceSetupStore) {
    val browser = LocalUriHandler.current
    var value by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(store.hasDownloadToken) }
    ActionRow("model-links", listOf(
        ActionButton("terms", "1. Accept terms", { browser.openUri("https://huggingface.co/neuphonic/neutts-mini-1") }),
        ActionButton("token", "2. Create read token", { browser.openUri("https://huggingface.co/settings/tokens") }),
    ))
    if (!saved) TextFieldRow(SettingsRow.Text("hf", "Hugging Face token", secret = true), value) { value = it }
    val save = {
        store.downloadAccess.save(value)
        value = ""
        saved = store.hasDownloadToken
    }
    val label = if (saved) "Remove shared token" else "Save token"
    ActionRow("token-access", listOf(ActionButton("save-token", label, save, enabled = store.keepsApiKey && (saved || value.isNotBlank()))))
}
