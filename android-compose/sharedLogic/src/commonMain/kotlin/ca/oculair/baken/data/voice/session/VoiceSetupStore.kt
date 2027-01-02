package ca.oculair.baken.data.voice.session

import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.SpeechModelName
import ca.oculair.baken.data.voice.SpeechVoiceName
import ca.oculair.baken.data.voice.VoiceEndpointSettings
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrants
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.endpoint.SpeechApiKey
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointAddress
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointClient
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointConfig
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointException
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointLocality
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.endpoint.SpeechTransportPolicy
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.speaker.SpeakerGate
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import ca.oculair.baken.data.voice.vad.SpeechThresholds
import ca.oculair.baken.data.voice.vad.ear.EarlyTurns
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The person's voice-mode tuning: how fast replies are spoken, how long a pause ends their turn, and
 * whether the server ear shows their words live.
 */
data class VoiceTuning(
    /** The speed replies are spoken at, sent to the speech endpoint. */
    val speechSpeed: SpeechSpeed = SpeechSpeed.Normal,
    /** The silence that ends a turn for the server ear (the device's recogniser decides its own). */
    val endOfTurnSilence: Duration = EndOfTurnPolicy.DEFAULT_TRAILING_SILENCE,
    /** Whether the server ear requests live partial transcripts; null follows the endpoint ([VoiceSetup.livePartials]). */
    val livePartials: Boolean? = null,
    /**
     * After this pause the server ear offers the turn's words before the end-of-turn silence, so
     * the agent starts sooner; the answer plays only once the turn ends with the same words, and
     * is dropped if the person goes on. Null (the default) waits for the end of the turn: an offer
     * the person talks past still reaches the conversation as a message whose run is stopped.
     */
    val earlyTurnPause: Duration? = null,
    /**
     * With an enrolled voice, how alike (cosine similarity of speaker embeddings, 0..1) speech over a
     * reply must sound to the enrolled voice to interrupt it. Higher refuses more TV and other people
     * and, in a noisy room, more of the person too.
     */
    val speakerThreshold: Float = SpeakerGate.DEFAULT_THRESHOLD,
) {
    init {
        require(speakerThreshold in 0f..1f) { "Speaker threshold outside 0..1" }
    }
}

// No playback reference is available here: demand a stronger detector score on an unprotected mic.
internal fun VoiceTuning.turnPolicy(echoCancelled: Boolean): EndOfTurnPolicy {
    val policy = EndOfTurnPolicy(trailingSilence = endOfTurnSilence)
    return if (echoCancelled) policy else policy.copy(echoGuard = SpeechThresholds(enter = 0.95f, exit = 0.85f))
}

/**
 * Whether the server ear requests live partial transcripts from the speech server at [server]: the
 * stored choice, or by default on only when that server is on this machine or the person's own
 * network ([SpeechEndpointLocality]); off with no server. The same rule holds for this device's own
 * server and for the one the host shares.
 */
internal fun VoiceTuning.livePartialsFor(server: SpeechEndpointUrl?): Boolean =
    livePartials ?: (server?.let(SpeechEndpointLocality::isLocal) == true)

/** What the person configured for voice mode, as stored. Never carries the API key itself. */
data class VoiceSetup(
    /** The speech endpoint and its model names. */
    val endpoint: VoiceEndpointSettings = VoiceEndpointSettings(),
    /** The destination grants the person recorded. */
    val grants: VoiceEndpointGrants = VoiceEndpointGrants(),
    /** Whether an API key is kept in the secure store. */
    val hasApiKey: Boolean = false,
    /**
     * The person asked to interrupt replies by speaking even though the microphone is not
     * echo-cancelled (they use headphones). Where it is echo-cancelled, speaking always interrupts.
     */
    val interruptBySpeaking: Boolean = false,
    /** Which ear voice mode listens with. */
    val listening: VoiceListening = VoiceListening.AUTOMATIC,
    /** Speech speed and end-of-turn silence. */
    val tuning: VoiceTuning = VoiceTuning(),
    /**
     * The person chose this device's own speech server even where the host shares one; ignored
     * while this device has none.
     */
    val deviceOnly: Boolean = false,
    /**
     * The shared server origin this device acknowledged sending its microphone audio to, once, when
     * it listens through the host; null when it has not. Never exported, like the grants.
     */
    val hostAudioAck: EndpointOrigin? = null,
    /** Which pipeline sits behind the voice loop's seams: the cascade (default) or the host's triage. */
    val pipeline: VoicePipeline = VoicePipeline.CASCADE,
    /** Whether the wake phrase starts voice mode while it is idle (opt-in; foreground only). */
    val wakeWord: Boolean = false,
) {
    /**
     * Whether the server ear transcribes the turn so far while the person speaks (live partial
     * transcripts, several requests per turn): the stored choice, or by default on only when the
     * endpoint is on this machine or a private network (no per-request cost, nothing leaves it).
     */
    val livePartials: Boolean
        get() = tuning.livePartialsFor(endpoint.baseUrl)

    /** Whether speaking over a reply interrupts it, on a microphone path that is [echoCancelled] or not. */
    fun bargeInByVoice(echoCancelled: Boolean): Boolean = echoCancelled || interruptBySpeaking

    /** Whether the person agreed to send both audio and reply text to the configured endpoint. */
    val consented: Boolean
        get() {
            val url = endpoint.baseUrl ?: return false
            return VoiceEndpointPayload.entries.all { grants.allows(url, it) }
        }

    /** Whether this device's own server is chosen over the host's shared one (and there is one). */
    val prefersDevice: Boolean get() = deviceOnly && endpoint.baseUrl != null

    /**
     * The grants a request checks: the recorded ones, plus audio for transcription to the shared
     * server's origin once this device acknowledged it ([hostAudioAck]).
     */
    val effectiveGrants: VoiceEndpointGrants
        get() = hostAudioAck?.let { grants.with(VoiceEndpointGrant(it, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION)) } ?: grants

    /**
     * What is missing before a session on [route] can start; null when it can. [serverEar] says the
     * session listens through the speech server (not the device's own recogniser). Through the host,
     * speaking needs the shared setup's speech to be available, and listening through the server
     * also needs its transcription and this device's acknowledgement for that server's origin; this
     * device's own setup is not consulted. Directly, it is [gap].
     */
    fun gapFor(route: VoiceRoute, serverEar: Boolean): VoiceSetupGap? {
        if (route !is VoiceRoute.Host) return gap
        val status = route.status
        return when {
            !status.speech.available -> VoiceSetupGap.HOST_INCOMPLETE
            !serverEar -> null
            !status.transcription.available -> VoiceSetupGap.HOST_INCOMPLETE
            route.origin == null || hostAudioAck != route.origin -> VoiceSetupGap.NO_DEVICE_ACK
            else -> null
        }
    }

    /** What is still missing before voice mode can start on this device's own server; null when it can. */
    val gap: VoiceSetupGap?
        get() {
            val url = endpoint.baseUrl ?: return VoiceSetupGap.NO_ENDPOINT
            return when {
                VoiceEndpointRules.problem(url.value, withKey = false) != null -> VoiceSetupGap.INVALID_ENDPOINT
                !consented -> VoiceSetupGap.NO_CONSENT
                else -> null
            }
        }
}

/**
 * What the person is editing in the Voice settings. [apiKey] null keeps the stored key, blank
 * removes it; a null model or voice keeps the stored name, a blank one returns to the default. Its
 * [toString] never prints the key.
 */
class VoiceSetupDraft(
    /** The base URL as typed. */
    val baseUrl: String,
    /** The API key as typed: null keeps the stored one, blank removes it. */
    val apiKey: String? = null,
    /** Whether the consent toggle is on. */
    val consent: Boolean = false,
    /** The transcription model as chosen: null keeps the stored one, blank returns to the default. */
    val transcriptionModel: String? = null,
    /** The speech model as chosen: null keeps the stored one, blank returns to the default. */
    val speechModel: String? = null,
    /** The voice as chosen: null keeps the stored one, blank returns to the default. */
    val voice: String? = null,
) {
    override fun toString(): String = "VoiceSetupDraft(keyTyped=${apiKey != null}, consent=$consent)"
}

/** The rules a speech endpoint address must meet, the same ones the endpoint client enforces. */
object VoiceEndpointRules {
    /**
     * Why [url] cannot be used, or null when it can: INVALID_ENDPOINT unless it is a plain http(s)
     * base URL (no query, fragment, user info or whitespace); with [withKey], INSECURE_TRANSPORT
     * unless it is https or plain http to a loopback host, since a key must never travel unencrypted.
     */
    fun problem(url: String, withKey: Boolean): VoiceErrorCode? {
        val address = SpeechEndpointUrl(url.trim())
        if (address.value.isEmpty() || EndpointOrigin.of(address) == null) return VoiceErrorCode.INVALID_ENDPOINT
        val resolved = SpeechEndpointAddress.resolve(address, emptyList()) ?: return VoiceErrorCode.INVALID_ENDPOINT
        return if (withKey && !SpeechTransportPolicy.protectsKey(resolved)) VoiceErrorCode.INSECURE_TRANSPORT else null
    }
}

/**
 * Voice mode's stored setup: the endpoint address and the destination grants in [settings], each in
 * its own value, and the API key only in [secrets], the store the app keeps server tokens in. With
 * no [secrets] ([keepsApiKey] false) a key is never stored anywhere. Nothing here logs.
 */
class VoiceSetupStore(
    private val settings: SecureSettingsStore,
    private val secrets: SecureSettingsStore?,
) {
    private val state = MutableStateFlow(readVoiceSetup(settings, storedKey != null))

    /** The stored setup, updated by every [save]. */
    val setup: StateFlow<VoiceSetup> = state.asStateFlow()

    internal val speakerFailed = MutableStateFlow(false)
    private val phone = MutableStateFlow(settings.getString("voice.phone") == "true")

    /** Explicit phone override, independent of saved host and endpoint credentials. */
    val phoneSpeech: StateFlow<Boolean> = phone.asStateFlow()

    /** Selects the phone for subsequent sessions without changing any server settings. */
    var phoneSelected: Boolean
        get() = phone.value
        set(enabled) {
            settings.putString("voice.phone", enabled.toString())
            phone.value = enabled
        }

    private val selectedListener = MutableStateFlow(settings.getString("voice.engine.listening"))

    /** Changes to the listening preference, including removal of a selected model. */
    val listeningSelection: StateFlow<String?> = selectedListener.asStateFlow()

    /** Preferred local listening plugin, or null for existing routing. */
    var listeningEngineId: String?
        get() = settings.getString("voice.engine.listening")
        set(value) {
            settings.writeName("voice.engine.listening", value.orEmpty())
            selectedListener.value = listeningEngineId
        }

    /** The last preset chosen for the speaking engine. */
    var speakingPreset: String?
        get() = settings.getString("voice.engine.preset")
        set(value) = settings.writeName("voice.engine.preset", value.orEmpty())

    internal val downloadToken get() = secrets?.getString(ca.oculair.baken.data.repository.SettingsSecureKeys.HUGGING_FACE_TOKEN)

    /** Whether gated model downloads have a credential. */
    val hasDownloadToken: Boolean get() = !downloadToken.isNullOrBlank()

    /** Shared gated-download credential editor. */
    val saveDownloadToken: (String) -> Unit = { value ->
        val key = ca.oculair.baken.data.repository.SettingsSecureKeys.HUGGING_FACE_TOKEN
        val store = checkNotNull(secrets)
        if (value.isBlank()) store.remove(key) else store.putString(key, value.trim())
    }

    /** Preferred local speaking plugin, or null for existing routing. */
    var speakingEngineId: String?
        get() = settings.getString("voice.engine.speaking")
        set(value) = settings.writeName("voice.engine.speaking", value.orEmpty())

    /** Whether this platform can keep an API key (in its secure store). */
    val keepsApiKey: Boolean get() = secrets != null

    /** The stored key, read only to build a request. */
    fun apiKey(): SpeechApiKey? = storedKey?.let(::SpeechApiKey)

    /**
     * Validates and stores [draft]: the address, a grant for both payloads to its origin when consent
     * is on (and none otherwise, so a changed address never inherits consent), and the key. Returns
     * the address problem and stores nothing when there is one.
     */
    fun save(draft: VoiceSetupDraft): VoiceErrorCode? {
        val key = keyAfter(draft)
        VoiceEndpointRules.problem(draft.baseUrl, withKey = key != null)?.let { return it }
        val url = SpeechEndpointUrl(draft.baseUrl.trim())
        settings.putString(KEY_BASE_URL, url.value)
        val origin = EndpointOrigin.of(url)
        val consented = if (draft.consent) origin else null
        val grants = consented?.let { granted -> VoiceEndpointPayload.entries.map { VoiceEndpointGrant(granted, it) } }.orEmpty()
        settings.putString(KEY_GRANTS, grants.joinToString(GRANT_SEPARATOR) { "${it.payload.name}$FIELD_SEPARATOR${it.origin.value}" })
        secrets.writeApiKey(draft.apiKey)
        settings.writeName(KEY_TRANSCRIPTION_MODEL, draft.transcriptionModel)
        settings.writeName(KEY_SPEECH_MODEL, draft.speechModel)
        settings.writeName(KEY_VOICE, draft.voice)
        state.value = readVoiceSetup(settings, storedKey != null)
        return null
    }

    /**
     * Whether [draft]'s endpoint answers, checked through the endpoint client without sending audio
     * or text (so it needs no consent): null when it does, else the address problem or the failure
     * code (UNREACHABLE, TIMED_OUT, UNAUTHORIZED, INSECURE_TRANSPORT). Uses and then closes [engine].
     */
    suspend fun check(draft: VoiceSetupDraft, engine: HttpClientEngine): VoiceErrorCode? =
        checkVoiceEndpoint(draft, engine, keyAfter(draft))

    /** Stores whether to interrupt replies by speaking without echo cancellation; takes effect from the next start. */
    fun setInterruptBySpeaking(enabled: Boolean) {
        settings.putString(KEY_INTERRUPT_BY_SPEAKING, enabled.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Stores the pipeline and wake-word choice together; both take effect from the next start. */
    fun setPipelineAndWakeWord(pipeline: VoicePipeline, wakeWord: Boolean) {
        settings.putString(KEY_PIPELINE, pipeline.name)
        settings.putString(KEY_WAKE_WORD, wakeWord.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Stores which ear voice mode listens with; takes effect from the next start. */
    fun setListening(listening: VoiceListening) {
        settings.putString(KEY_LISTENING, listening.name)
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Stores the speed replies are spoken at; takes effect from the next segment. */
    fun setSpeechSpeed(speed: SpeechSpeed) {
        settings.putString(KEY_SPEECH_SPEED, speed.value.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Whether the microphone is off (its capture and speech recognition stop); the person's switch, kept across sessions. */
    val microphoneOff: Boolean get() = settings.getString(KEY_MICROPHONE_OFF) == "true"

    /** Stores whether the microphone is off; takes effect at once, in a running session too. */
    fun setMicrophoneOff(off: Boolean) {
        settings.putString(KEY_MICROPHONE_OFF, off.toString())
    }

    /** Whether replies are read aloud; the person's switch, kept across sessions. */
    val readAloud: Boolean get() = settings.getString(KEY_READ_ALOUD_OFF) != "true"

    /** Stores whether replies are read aloud; takes effect at once, in a running session too. */
    fun setReadAloud(on: Boolean) {
        settings.putString(KEY_READ_ALOUD_OFF, (!on).toString())
    }

    /** Whether the server ear shows the person's words live; see [VoiceSetup.livePartials]. */
    val livePartials: Boolean get() = state.value.livePartials

    /** Stores whether to request live partial transcripts; null returns to the endpoint-based default. Takes effect from the next start. */
    fun setLivePartials(enabled: Boolean?) {
        if (enabled == null) settings.remove(KEY_LIVE_PARTIALS) else settings.putString(KEY_LIVE_PARTIALS, enabled.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Stores whether to use this device's own speech server even where the host shares one; from the next start. */
    fun setDeviceOnly(enabled: Boolean) {
        settings.putString(KEY_DEVICE_ONLY, enabled.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /**
     * Records this device's one-time acknowledgement that its microphone audio may go to the shared
     * speech server at [origin]; null withdraws it. Takes effect at the next request.
     */
    fun acknowledgeHostAudio(origin: EndpointOrigin?) {
        if (origin == null) settings.remove(KEY_HOST_AUDIO_ACK) else settings.putString(KEY_HOST_AUDIO_ACK, origin.value)
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /**
     * Removes this device's own speech server: its address, grants, model and voice names and key;
     * with [keyOnly], only the key (it moved to the host) and the rest stays. Tuning and choices stay.
     */
    fun clearEndpoint(keyOnly: Boolean = false) {
        if (!keyOnly) {
            listOf(KEY_BASE_URL, KEY_GRANTS, KEY_TRANSCRIPTION_MODEL, KEY_SPEECH_MODEL, KEY_VOICE).forEach(settings::remove)
        }
        secrets?.remove(KEY_API_KEY)
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /**
     * Stores the pause after which the server ear offers a turn's words early, clamped to the
     * allowed range; null turns early offers off. Takes effect from the next start.
     */
    fun setEarlyTurnPause(pause: Duration?) {
        if (pause == null) {
            settings.remove(KEY_EARLY_TURN_PAUSE_MS)
        } else {
            val clamped = pause.coerceIn(EarlyTurns.MIN_PAUSE, EndOfTurnPolicy.MAX_TRAILING_SILENCE)
            settings.putString(KEY_EARLY_TURN_PAUSE_MS, clamped.inWholeMilliseconds.toString())
        }
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** Stores the silence that ends a turn, clamped to the allowed range; takes effect from the next start. */
    fun setEndOfTurnSilence(silence: Duration) {
        val clamped = silence.coerceIn(EndOfTurnPolicy.MIN_TRAILING_SILENCE, EndOfTurnPolicy.MAX_TRAILING_SILENCE)
        settings.putString(KEY_END_OF_TURN_SILENCE_MS, clamped.inWholeMilliseconds.toString())
        state.value = readVoiceSetup(settings, storedKey != null)
    }

    /** The key a [draft] would leave stored: the typed one, none when blanked, else the stored one. */
    fun keyAfter(draft: VoiceSetupDraft): String? = when {
        secrets == null -> null
        draft.apiKey == null -> storedKey
        else -> draft.apiKey.trim().takeIf { it.isNotEmpty() }
    }


    private val storedKey: String? get() = secrets?.getString(KEY_API_KEY)?.takeIf { it.isNotBlank() }

    /** The stored keys. */
    companion object {
        /** The endpoint's base URL. */
        const val KEY_BASE_URL: String = "voice.endpoint.baseUrl"

        /** The destination grants, kept apart from the settings so an export never carries consent. */
        const val KEY_GRANTS: String = "voice.endpoint.grants"

        /** The API key; hosts must register it as a sensitive key of their secure store. */
        const val KEY_API_KEY: String = "voice.endpoint.apiKey"

        /** Whether to interrupt replies by speaking on a microphone without echo cancellation. */
        const val KEY_INTERRUPT_BY_SPEAKING: String = "voice.interruptBySpeaking"

        /** Which ear voice mode listens with ([VoiceListening]). */
        const val KEY_LISTENING: String = "voice.listening"

        /** Whether the microphone is off (capture and speech recognition stopped). */
        const val KEY_MICROPHONE_OFF: String = "voice.microphoneOff"

        /** Whether replies are not read aloud (no sentence is generated). */
        const val KEY_READ_ALOUD_OFF: String = "voice.readAloudOff"

        /** The speech speed multiplier ([SpeechSpeed]). */
        const val KEY_SPEECH_SPEED: String = "voice.speechSpeed"

        /** The server ear's end-of-turn silence, in milliseconds. */
        const val KEY_END_OF_TURN_SILENCE_MS: String = "voice.endOfTurnSilenceMs"

        /** Whether to request live partial transcripts; absent follows the endpoint. */
        const val KEY_LIVE_PARTIALS: String = "voice.livePartials"

        /** The pause after which the server ear offers a turn's words early, in milliseconds; absent is off. */
        const val KEY_EARLY_TURN_PAUSE_MS: String = "voice.earlyTurnPauseMs"

        /** Stored [VoiceTuning.speakerThreshold] (0..1); absent is the default. */
        const val KEY_SPEAKER_THRESHOLD: String = "voice.speakerThreshold"

        /** Whether to use this device's own speech server even where the host shares one. */
        const val KEY_DEVICE_ONLY: String = "voice.endpoint.deviceOnly"

        /** The shared server origin this device acknowledged sending its audio to; kept apart like the grants. */
        const val KEY_HOST_AUDIO_ACK: String = "voice.host.audioAck"

        /** Which pipeline voice mode runs on ([VoicePipeline]). */
        const val KEY_PIPELINE: String = "voice.pipeline"

        /** Whether the wake phrase starts voice mode (opt-in). */
        const val KEY_WAKE_WORD: String = "voice.wakeWord"

        /** The transcription model on this device's own server; absent uses the default. */
        const val KEY_TRANSCRIPTION_MODEL: String = "voice.endpoint.transcriptionModel"

        /** The speech model on this device's own server; absent uses the default. */
        const val KEY_SPEECH_MODEL: String = "voice.endpoint.speechModel"

        /** The voice on this device's own server; absent uses the default. */
        const val KEY_VOICE: String = "voice.endpoint.voice"

    }
}

private const val GRANT_SEPARATOR = "\n"
private const val FIELD_SEPARATOR = " "

/** Stores [typed] as the API key in this secure store (blank removes it, null keeps it); nothing without a store. */
private fun SecureSettingsStore?.writeApiKey(typed: String?) {
    val store = this ?: return
    val key = typed?.trim() ?: return
    if (key.isEmpty()) store.remove(VoiceSetupStore.KEY_API_KEY) else store.putString(VoiceSetupStore.KEY_API_KEY, key)
}

/** Stores [chosen] under [key] (blank removes it, null keeps it). */
private fun SecureSettingsStore.writeName(key: String, chosen: String?) {
    val name = chosen?.trim() ?: return
    if (name.isEmpty()) remove(key) else putString(key, name)
}

/** The stored address and names in [settings]; an absent name is the default. */
private fun readEndpoint(settings: SecureSettingsStore): VoiceEndpointSettings {
    val defaults = VoiceEndpointSettings()
    fun name(key: String): String? = settings.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
    return VoiceEndpointSettings(
        baseUrl = settings.getString(VoiceSetupStore.KEY_BASE_URL)?.takeIf { it.isNotBlank() }?.let(::SpeechEndpointUrl),
        transcriptionModel = name(VoiceSetupStore.KEY_TRANSCRIPTION_MODEL)?.let(::SpeechModelName) ?: defaults.transcriptionModel,
        speechModel = name(VoiceSetupStore.KEY_SPEECH_MODEL)?.let(::SpeechModelName) ?: defaults.speechModel,
        voice = name(VoiceSetupStore.KEY_VOICE)?.let(::SpeechVoiceName) ?: defaults.voice,
    )
}

/** The stored speed, end-of-turn silence and live-partials choice in [settings]. */
private fun readTuning(settings: SecureSettingsStore): VoiceTuning {
    val speed = settings.getString(VoiceSetupStore.KEY_SPEECH_SPEED)?.toFloatOrNull()?.let(SpeechSpeed::coerce) ?: SpeechSpeed.Normal
    val silence = settings.getString(VoiceSetupStore.KEY_END_OF_TURN_SILENCE_MS)?.toLongOrNull()?.milliseconds
        ?.coerceIn(EndOfTurnPolicy.MIN_TRAILING_SILENCE, EndOfTurnPolicy.MAX_TRAILING_SILENCE)
    val partials = settings.getString(VoiceSetupStore.KEY_LIVE_PARTIALS)?.toBooleanStrictOrNull()
    val early = settings.getString(VoiceSetupStore.KEY_EARLY_TURN_PAUSE_MS)?.toLongOrNull()?.milliseconds
        ?.coerceIn(EarlyTurns.MIN_PAUSE, EndOfTurnPolicy.MAX_TRAILING_SILENCE)
    val speaker = settings.getString(VoiceSetupStore.KEY_SPEAKER_THRESHOLD)?.toFloatOrNull()?.takeIf { it in 0f..1f }
        ?: SpeakerGate.DEFAULT_THRESHOLD
    return VoiceTuning(speed, silence ?: EndOfTurnPolicy.DEFAULT_TRAILING_SILENCE, partials, early, speaker)
}

/** The grants stored as `PAYLOAD origin` lines. */
private fun parseGrants(text: String): Set<VoiceEndpointGrant> = text.split(GRANT_SEPARATOR).mapNotNull { entry ->
    val payload = VoiceEndpointPayload.entries.firstOrNull { entry.startsWith("${it.name}$FIELD_SEPARATOR") }
    payload?.let { VoiceEndpointGrant(EndpointOrigin(entry.removePrefix("${it.name}$FIELD_SEPARATOR")), it) }
}.toSet()

private fun readVoiceSetup(settings: SecureSettingsStore, hasApiKey: Boolean): VoiceSetup = VoiceSetup(
    endpoint = readEndpoint(settings),
    grants = VoiceEndpointGrants(parseGrants(settings.getString(VoiceSetupStore.KEY_GRANTS).orEmpty())),
    hasApiKey = hasApiKey,
    interruptBySpeaking = settings.getString(VoiceSetupStore.KEY_INTERRUPT_BY_SPEAKING) == true.toString(),
    listening = VoiceListening.entries.firstOrNull { it.name == settings.getString(VoiceSetupStore.KEY_LISTENING) }
        ?: VoiceListening.AUTOMATIC,
    tuning = readTuning(settings),
    deviceOnly = settings.getString(VoiceSetupStore.KEY_DEVICE_ONLY) == true.toString(),
    hostAudioAck = settings.getString(VoiceSetupStore.KEY_HOST_AUDIO_ACK)?.takeIf { it.isNotBlank() }?.let(::EndpointOrigin),
    pipeline = VoicePipeline.entries.firstOrNull { it.name == settings.getString(VoiceSetupStore.KEY_PIPELINE) }
        ?: VoicePipeline.CASCADE,
    wakeWord = settings.getString(VoiceSetupStore.KEY_WAKE_WORD) == true.toString(),
)

private suspend fun checkVoiceEndpoint(draft: VoiceSetupDraft, engine: HttpClientEngine, key: String?): VoiceErrorCode? {
    VoiceEndpointRules.problem(draft.baseUrl, withKey = key != null)?.let {
        engine.close()
        return it
    }
    val config = SpeechEndpointConfig(SpeechEndpointUrl(draft.baseUrl.trim()), key?.let(::SpeechApiKey))
    val client = SpeechEndpointClient(engine, config)
    return try {
        client.checkReachable()
        null
    } catch (failure: SpeechEndpointException) {
        failure.code
    } finally {
        client.close()
        engine.close()
    }
}
