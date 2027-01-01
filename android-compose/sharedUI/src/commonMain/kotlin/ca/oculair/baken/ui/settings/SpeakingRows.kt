package ca.oculair.baken.ui.settings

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
    NoteRow(SettingsRow.Note("speaking-title", SettingsStatus("Speaking")))
    ActionRow("speaking-default", listOf(ActionButton("reset-speaker", default, { select(null) }, enabled = choice != null)))
    entries.forEach {
        EngineRow(it, panel, it.id == choice, select)
        if (!it.adjustableSpeed) NoteRow(SettingsRow.Note("fixed-speed", SettingsStatus(stringResource(Res.string.voice_fixed_speed))))
        SpeakerCredits()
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
        store.saveDownloadToken(value)
        value = ""
        saved = store.hasDownloadToken
    }
    val label = if (saved) "Remove shared token" else "Save token"
    ActionRow("token-access", listOf(ActionButton("save-token", label, save, enabled = store.keepsApiKey && (saved || value.isNotBlank()))))
}

@Composable
private fun SettingsScope.SpeakerCredits() {
    val browser = LocalUriHandler.current
    val source = "https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa"
    val info = "Neuphonic Limited 2025–2026. Commercial use below USD 1 million annual revenue. " +
        "Arthur: VCTK 0.92, University of Edinburgh, Yamagishi et al. (2019), p232_010_mic1. " +
        "Nora: Google FLEURS, Conneau et al. (2022), en_us 16941394748691877131. " +
        "Both CC BY 4.0, cleaned with NVIDIA RE-USE and encoded. Nora transcript: FLoRes, CC BY-SA 4.0."
    NoteRow(SettingsRow.Note("voice-credits", SettingsStatus(info)))
    ActionRow("voice-license", listOf(
        ActionButton("license", "NeuTTS Open License 1.1", { browser.openUri("$source/LICENSE") }),
        ActionButton("credits", "Voice sources", { browser.openUri("$source/neutts/voices/VOICES.md") }),
    ))
}
