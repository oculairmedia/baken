package ca.oculair.baken.ui.chat.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.routing.VoiceRoutingSettings
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.catalog.SpeechCatalog
import ca.oculair.baken.data.voice.endpoint.EndpointSpeechCatalog
import ca.oculair.baken.data.voice.host.client.HostVoiceLink
import ca.oculair.baken.data.voice.host.client.SharedVoiceSetup
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import ca.oculair.baken.data.voice.pipeline.factory.HostTurnAccess
import ca.oculair.baken.data.voice.pipeline.factory.turnAccess
import ca.oculair.baken.data.voice.pipeline.wake.HostWakeWords
import ca.oculair.baken.data.voice.session.choice.WakeWordProvider
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.session.VoiceModeController
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.data.voice.session.VoicePress
import ca.oculair.baken.data.voice.session.VoiceSetupDraft
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import androidx.compose.runtime.collectAsState
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.session.migration.VoiceSetupMigration
import ca.oculair.baken.data.voice.audio.port.echoCancelled
import ca.oculair.baken.data.voice.pipeline.wake.HostSpeakerModel
import ca.oculair.baken.data.voice.speaker.SpeakerVoice
import ca.oculair.baken.data.voice.speaker.clientstore.SpeakerTemplateStore
import ca.oculair.baken.data.voice.session.words.LiveCallWords
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Host connection and optional enrolled-speaker verification for this device. */
class VoiceSetupHost(val link: HostVoiceLink, val speaker: SpeakerVoice?)

/**
 * Voice mode's stored setup and its reachability check, shared by the chat (to start) and the
 * Settings page (to edit), with the speech server the host shares with every device ([shared], null
 * where there is no host connection). [check] contacts this device's own server without sending
 * audio or text, and so does [catalog], which lists its models and voices (null where it cannot).
 */
class VoiceSetupAccess(
    /** The stored setup. */
    val store: VoiceSetupStore,
    /** Whether this platform's voice microphone cancels its own echo (then speaking always interrupts). */
    val echoCancelled: Boolean = false,
    /** Whether, and how, this device recognises speech itself (the Listening setting says so). */
    val localListening: LocalSpeechAvailability = LocalSpeechAvailability.UNAVAILABLE,
    /** The host's shared speech setup, reached over the host connection; null without one. */
    val shared: SharedVoiceSetup? = null,
    /** Where wake-word engines come from on this platform; null where voice mode offers no wake phrase. */
    val wakeWords: WakeWordProvider? = null,
    /** A draft's server's models and voices, asked directly with the key the draft would keep; null where not offered. */
    val catalog: (suspend (VoiceSetupDraft) -> SpeechCatalog)? = null,
    /** Optional host routing and device sensitivity settings. */
    val routing: VoiceRoutingSettings? = null,
    internal val host: VoiceSetupHost? = null,
    /** Whether a draft's server answers: null when it does, else why not. */
    val check: suspend (VoiceSetupDraft) -> VoiceErrorCode?,
) {
    internal val hostLink: HostVoiceLink? get() = host?.link
    val speaker: SpeakerVoice? get() = host?.speaker

    /** Host-triage turns, over the same connection as live calls. */
    val hostTurns: HostTurnAccess? by lazy { hostLink?.turnAccess() }

    /** Moving this device's own server to the host; null without a host connection. */
    val migration: VoiceSetupMigration? by lazy { shared?.let { VoiceSetupMigration(store, it) } }
    internal var downloads: ca.oculair.baken.ui.settings.engine.EnginePanel? = null
}

/** The voice setup, where the platform offers voice mode; provided by the shell. */
internal val LocalVoiceSetup = staticCompositionLocalOf<VoiceSetupAccess?> { null }

/**
 * Draws the Voice settings over the chat; its argument is called when the person is done, with
 * whether they saved a complete setup. Provided by the shell, which owns the Settings sections.
 */
internal val LocalVoiceSetupPane = staticCompositionLocalOf<(@Composable (onDone: (saved: Boolean) -> Unit) -> Unit)?> { null }

/**
 * Draws the Voice editor as the Providers page lays it out, in the modifier's bounds. Provided by the shell,
 * which owns the Settings sections, so the Providers pane lists voice without depending on them.
 */
internal val LocalVoiceProviderPage = staticCompositionLocalOf<(@Composable (Modifier) -> Unit)?> { null }

/** Navigates to Providers' voice page when the shell can offer it, otherwise the modal is used. */
internal val LocalOpenVoiceSettings = staticCompositionLocalOf<(() -> Unit)?> { null }

/** The chat page's voice mode, or null where it is not offered; read by the chat bar. */
internal val LocalVoiceMode = staticCompositionLocalOf<VoiceModeHandle?> { null }

/**
 * The voice setup over [settings], the store the host keeps server tokens in, so the API key lands
 * in it (desktop registers the key as one of its encrypted keys), and the host's shared speech setup
 * over [hostLink] (the host connection; null where there is none). Null where voice mode is not offered.
 */
@Composable
internal fun rememberVoiceSetupAccess(settings: SecureSettingsStore, hostLink: HostVoiceLink? = null): VoiceSetupAccess? {
    if (!voiceModeSupported) return null
    val store = remember(settings) { VoiceSetupStore(settings = settings, secrets = settings) }
    val audio = rememberVoiceAudio(store)
    val selected = store.listeningSelection.collectAsState().value
    val shared = remember(hostLink) { hostLink?.let(::SharedVoiceSetup) }
    return remember(store, audio, hostLink, selected) {
        val echoCancelled = audio?.echoCancelled == true
        val local = audio?.localRecognizer()?.availability(null) ?: LocalSpeechAvailability.UNAVAILABLE
        // The wake phrase is offered only where this platform can run it and a host assigns the phrases.
        val wakeWords = hostLink?.let { link ->
            audio?.wakeWords()?.let { environment -> HostWakeWords(link, environment, enabled = { store.setup.value.wakeWord }) }
        }
        val catalog: suspend (VoiceSetupDraft) -> SpeechCatalog = { draft ->
            withContext(speechEndpointIoDispatcher) {
                EndpointSpeechCatalog.list(draft.baseUrl, store.keyAfter(draft), newSpeechHttpEngine(draft.baseUrl.trim()))
            }
        }
        // The speaker model comes from the host like the wake front end; the enrolled voice stays on this device.
        val speaker = hostLink?.let { link ->
            audio?.speakerModel()?.let { model -> SpeakerVoice(SpeakerTemplateStore(settings), HostSpeakerModel(link, model)) }
        }
        VoiceSetupAccess(
            store, echoCancelled, local, shared, wakeWords, catalog, host = hostLink?.let { VoiceSetupHost(it, speaker) },
        ) { draft ->
            withContext(speechEndpointIoDispatcher) {
                store.check(draft, newSpeechHttpEngine(draft.baseUrl.trim()))
            }
        }
    }
}

/**
 * A page's voice mode: its controller, what the chat bar shows of it (its state, the smoothed
 * microphone and playback levels, the words heard so far, the voice card's feed and a hand-over to
 * the server; the controller's own unless a test pins them) and whether the Voice settings pane is
 * open over the chat.
 */
@Stable
internal class VoiceModeHandle internal constructor(
    /** The controller the button and the status strip drive. */
    val controller: VoiceModeController,
    internal val state: StateFlow<VoiceModeState> = controller.state,
    internal val microphoneLevel: StateFlow<Float> = controller.microphoneLevel,
    internal val playbackLevel: StateFlow<Float> = controller.playbackLevel,
    internal val partialTranscript: StateFlow<VoiceText?> = controller.partialTranscript,
    /** What the voice card reads beyond the state: the reply's spoken pieces and the controls it offers. */
    internal val cardFeed: VoiceCardFeed = controllerVoiceCardFeed(controller),
    internal val liveWords: StateFlow<LiveCallWords?> = controller.liveWords,
    private val canCall: () -> Boolean = { false },
    internal val pipelineStore: VoiceSetupStore? = null,
) {
    /** Only the currently playing message owns the highlight. */
    internal val spokenMessage = kotlinx.coroutines.flow.combine(state, cardFeed.spokenSegments) { phase, pieces ->
        val playing = playbackPiece(phase, pieces)
        playing?.messageId?.let { id -> SpokenMessage(id.value, pieces.filter { it.messageId == id }) }
    }

    internal val handover: StateFlow<LocalHandoverReason?> = controller.handover

    /** When the current call started, so a voice strip that leaves and returns keeps its clock. */
    internal var callStartedAt: Long? = null

    /** Whether the person folded the voice card down to its header line; kept across voice sessions. */
    internal var cardCollapsed: Boolean by mutableStateOf(false)

    /** Whether the person closed this session's hand-over notice; reset when the session ends. */
    internal var handoverClosed: Boolean by mutableStateOf(false)

    /** Whether the Voice settings pane is showing (a press found the setup incomplete). */
    var setupOpen: Boolean by mutableStateOf(false)

    /**
     * The voice button: starts or stops voice mode, interrupts the reply while it is spoken, or opens
     * the Voice settings when setup is missing.
     */
    fun press() {
        // A host that offers live calls takes the one voice control; otherwise the voice loop runs.
        if (!state.value.active && canCall()) return controller.escalate()
        if (controller.press() == VoicePress.OPEN_SETUP) setupOpen = true
    }

    /** A switch restarts the loop, so it waits until the agent is not mid-reply. */
    internal val canSwitchPipeline: Boolean
        get() = state.value.let { it != VoiceModeState.WaitingForReply && it != VoiceModeState.Speaking }

    internal fun switchPipeline(pipeline: VoicePipeline) {
        val store = pipelineStore ?: return
        val current = store.setup.value
        if (current.pipeline == pipeline || !canSwitchPipeline) return
        store.setPipelineAndWakeWord(pipeline, current.wakeWord)
        if (controller.state.value.active) {
            // The controller serializes teardown before opening the new microphone and speaker.
            controller.stop()
            controller.start()
        }
    }
}

/** The Voice settings pane over the chat while [handle] asks for it; a complete save presses again. */
@Composable
internal fun VoiceSetupPaneHost(handle: VoiceModeHandle?) {
    if (handle == null || !handle.setupOpen) return
    val navigate = LocalOpenVoiceSettings.current
    if (navigate != null) {
        LaunchedEffect(handle, navigate) {
            handle.setupOpen = false
            navigate()
        }
        return
    }
    val pane = LocalVoiceSetupPane.current ?: return
    pane { saved ->
        handle.setupOpen = false
        if (saved) handle.press()
    }
}

/** One timeline row and its own playback history. */
internal data class SpokenMessage(
    val id: String,
    val segments: List<ca.oculair.baken.data.voice.output.SpokenSegment>,
)

/** Gaps between audio pieces do not end a speaking turn. */
internal fun playbackPiece(phase: VoiceModeState, pieces: List<ca.oculair.baken.data.voice.output.SpokenSegment>) =
    pieces.lastOrNull()?.takeIf { phase == VoiceModeState.Speaking }
