package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.manifest.AudioCapability
import com.letta.mobile.data.voice.backend.manifest.AudioTransport
import com.letta.mobile.data.voice.backend.manifest.BargeInMode
import com.letta.mobile.data.voice.backend.manifest.BargeInResumeExtension
import com.letta.mobile.data.voice.backend.manifest.ContextBudget
import com.letta.mobile.data.voice.backend.manifest.Flag
import com.letta.mobile.data.voice.backend.manifest.InputControlExtension
import com.letta.mobile.data.voice.backend.manifest.ManifestMode
import com.letta.mobile.data.voice.backend.manifest.PersonaLimit
import com.letta.mobile.data.voice.backend.manifest.Pipeline
import com.letta.mobile.data.voice.backend.manifest.PluginExtensions
import com.letta.mobile.data.voice.backend.manifest.PluginLimits
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.manifest.SessionUpdateExtension
import com.letta.mobile.data.voice.backend.manifest.SessionUpdateField
import com.letta.mobile.data.voice.backend.manifest.SpeechBoundaries
import com.letta.mobile.data.voice.backend.manifest.TimingCapability
import com.letta.mobile.data.voice.backend.manifest.TokenizerHint
import com.letta.mobile.data.voice.backend.manifest.ToolsExtension
import com.letta.mobile.data.voice.backend.manifest.TurnTaking
import com.letta.mobile.data.voice.backend.manifest.VoicePreset
import com.letta.mobile.data.voice.backend.manifest.VoicesCapability
import com.letta.mobile.data.voice.backend.port.ClientAudio
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire

/**
 * The capability manifest of the legacy Realtime adapter in front of PersonaPlex, as the PersonaPlex handshake fixture of the
 * contract states it. The adapter publishes no manifest; this is what it does, written down once, and it goes away with the shim
 * when the real PersonaPlex plugin lands.
 */
internal object LegacyManifest {
    const val REVISION = "legacy-realtime-personaplex-1"
    private const val CONTEXT_TOKENS = 375
    private const val CHARS_PER_TOKEN = 3.5
    private const val ESTIMATE_MARGIN = 0.15
    private const val SETUP_TIMEOUT_MS = 8_500L
    private const val BARGE_HOLD_MS = 1_500L

    /** The one preset voice the adapter's voice prompt names. */
    private const val VOICE = "alba"

    private val audio = AudioCapability(
        formats = listOf(ClientAudio.format.copy(frameSamples = FRAME_SAMPLES, native = true)),
        transport = AudioTransport.BASE64,
        maxEventBytes = HostVoiceV2Wire.MAX_LIVE_AUDIO_BYTES,
    )

    /** The manifest. */
    val manifest = PluginManifest(
        revision = REVISION,
        pipeline = Pipeline.DUPLEX,
        mode = ManifestMode.FULL_DUPLEX,
        turnTaking = TurnTaking.NATIVE,
        bargeIn = BargeInMode.NATIVE,
        userAsr = com.letta.mobile.data.voice.backend.manifest.UserAsr.PARTIALS,
        timing = TimingCapability("session_open_monotonic_ms", SpeechBoundaries.PLUGIN_VAD),
        context = ContextBudget(CONTEXT_TOKENS, null, TokenizerHint("sentencepiece", "personaplex-spm", CHARS_PER_TOKEN, ESTIMATE_MARGIN)),
        persona = PersonaLimit(),
        audioIn = audio,
        audioOut = audio,
        voices = VoicesCapability(listOf(VoicePreset(VOICE, "Warm, easygoing")), VOICE),
        locales = listOf("en"),
        limits = PluginLimits(maxSessions = 1, setupTimeoutMs = SETUP_TIMEOUT_MS),
        extensions = PluginExtensions(
            tools = ToolsExtension(delegationTool = DELEGATE_TOOL, acceptsProgress = false, maxTools = 1),
            playbackFeedback = Flag(),
            bargeInResume = BargeInResumeExtension(BARGE_HOLD_MS),
            sessionUpdate = SessionUpdateExtension(listOf(SessionUpdateField.TURN_DETECTION)),
            inputControl = InputControlExtension(textInput = false, seededOpening = true),
            endProposals = Flag(),
        ),
    )

    /** The one tool the adapter calls: the hand-off to the real agent. */
    const val DELEGATE_TOOL = "delegate_to_chat"
    private const val FRAME_SAMPLES = 1_920
}
