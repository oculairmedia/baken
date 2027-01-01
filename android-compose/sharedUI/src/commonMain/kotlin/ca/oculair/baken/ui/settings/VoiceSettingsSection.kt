package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import ca.oculair.baken.ui.scroll.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.settings.SettingsOption
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.settings.SettingsTone
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.catalog.SpeechCatalogSource
import ca.oculair.baken.data.voice.host.client.HostVoiceState
import ca.oculair.baken.data.voice.session.VoiceEndpointRules
import ca.oculair.baken.data.voice.session.VoiceListening
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.VoiceSetupDraft
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_phone_help
import ca.oculair.baken.sharedui.resources.voice_phone_title
import ca.oculair.baken.sharedui.resources.voice_phone_network
import ca.oculair.baken.ui.chat.voice.phoneNetwork
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.sharedui.resources.voice_settings_consent
import ca.oculair.baken.sharedui.resources.voice_settings_consent_help
import ca.oculair.baken.sharedui.resources.voice_settings_interrupt
import ca.oculair.baken.sharedui.resources.voice_settings_interrupt_builtin
import ca.oculair.baken.sharedui.resources.voice_settings_interrupt_help
import ca.oculair.baken.sharedui.resources.voice_settings_key
import ca.oculair.baken.sharedui.resources.voice_settings_key_remove
import ca.oculair.baken.sharedui.resources.voice_settings_key_saved
import ca.oculair.baken.sharedui.resources.voice_settings_listening
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_cascade
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_cascade_help
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_host
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_host_help
import ca.oculair.baken.sharedui.resources.voice_settings_wake_word
import ca.oculair.baken.sharedui.resources.voice_settings_wake_word_help
import ca.oculair.baken.sharedui.resources.voice_settings_listening_automatic
import ca.oculair.baken.sharedui.resources.voice_settings_listening_automatic_help
import ca.oculair.baken.sharedui.resources.voice_settings_listening_local
import ca.oculair.baken.sharedui.resources.voice_settings_listening_local_help
import ca.oculair.baken.sharedui.resources.voice_settings_listening_local_unavailable
import ca.oculair.baken.sharedui.resources.voice_settings_listening_server
import ca.oculair.baken.sharedui.resources.voice_settings_listening_server_help
import ca.oculair.baken.sharedui.resources.voice_settings_reachable
import ca.oculair.baken.sharedui.resources.voice_settings_save
import ca.oculair.baken.sharedui.resources.voice_settings_saved
import ca.oculair.baken.sharedui.resources.voice_settings_supporting
import ca.oculair.baken.sharedui.resources.voice_settings_test
import ca.oculair.baken.sharedui.resources.voice_settings_testing
import ca.oculair.baken.sharedui.resources.voice_settings_title
import ca.oculair.baken.sharedui.resources.voice_settings_url
import ca.oculair.baken.sharedui.resources.voice_settings_url_help
import ca.oculair.baken.sharedui.resources.voice_settings_url_placeholder
import ca.oculair.baken.sharedui.resources.voice_setup_title
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import ca.oculair.baken.ui.chat.voice.voiceErrorText
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource


private fun outcomeOf(code: VoiceErrorCode?, success: StringResource): VoiceOutcome =
    code?.let { VoiceOutcome(voiceErrorText(it), SettingsTone.Error) } ?: VoiceOutcome(success, SettingsTone.Positive)

/** What the Voice section is editing: kept in memory only (a typed key never enters saved UI state). */
@Stable
private class VoiceForm(
    private val access: VoiceSetupAccess,
    url: String,
    consent: Boolean,
    val names: VoiceNamesDraft,
    private val scope: CoroutineScope,
) {
    var url: String by mutableStateOf(url)
    var key: String by mutableStateOf("")
    var consent: Boolean by mutableStateOf(consent)
    var outcome: VoiceOutcome? by mutableStateOf(null)
    var testing: Boolean by mutableStateOf(false)

    val draft: VoiceSetupDraft
        get() = VoiceSetupDraft(
            url,
            key.takeIf { it.isNotEmpty() },
            consent,
            names[VoiceNameKind.TRANSCRIPTION],
            names[VoiceNameKind.SPEECH],
            names[VoiceNameKind.VOICE],
        )

    /** The address problem under the endpoint client's rules, counting the key that would be kept. */
    val problem: VoiceErrorCode? get() = VoiceEndpointRules.problem(url, withKey = access.store.keyAfter(draft) != null)

    /** Applies an edit and clears the last outcome. */
    fun edit(change: VoiceForm.() -> Unit) {
        change()
        outcome = null
    }

    fun save(onSaved: ((ready: Boolean) -> Unit)?) {
        val error = access.store.save(draft)
        outcome = outcomeOf(error, Res.string.voice_settings_saved)
        if (error != null) return
        key = ""
        onSaved?.invoke(access.store.setup.value.gap == null)
    }

    fun test() {
        testing = true
        scope.launch {
            outcome = outcomeOf(access.check(draft), Res.string.voice_settings_reachable)
            testing = false
        }
    }

    fun removeKey() {
        key = ""
        outcome = outcomeOf(access.store.save(VoiceSetupDraft(url, apiKey = "", consent = consent)), Res.string.voice_settings_saved)
    }
}

/**
 * The Voice section. Where the connected host shares a speech server, it shows that server as the
 * host reports it (address, whether a key is kept, models, reachability), an admin device's editor
 * for it and this device's own choices (its one-time audio acknowledgement, using its own server
 * instead); nothing asks for a server here then. An admin device whose host has none sets one up for
 * every device. Otherwise it is this device's own server: its URL (validated by the endpoint
 * client's own rules, its problem shown under the field), an optional API key where the platform
 * keeps keys in its secure store (typed keys live only in memory until saved, never in saved UI
 * state), the plain-language consent to send audio and reply text to that server, Save, a Test that
 * only checks the server answers, and the offer to share it with every device. Which ear listens
 * and whether speaking interrupts are this device's settings either way. [onSaved] hears each
 * successful save, with whether voice mode can now start.
 */
@Composable
internal fun VoiceSettingsSection(access: VoiceSetupAccess, modifier: Modifier = Modifier, onSaved: ((ready: Boolean) -> Unit)? = null) {
    VoiceSettingsContent(access, modifier, onSaved, providerPage = false)
}

/** The same voice editor in the Providers page's scrolling layout. */
@Composable
internal fun VoiceProviderPage(access: VoiceSetupAccess, modifier: Modifier = Modifier) {
    VoiceSettingsContent(access, modifier, onSaved = null, providerPage = true)
}

@Composable
private fun VoiceSettingsContent(
    access: VoiceSetupAccess,
    modifier: Modifier,
    onSaved: ((ready: Boolean) -> Unit)?,
    providerPage: Boolean,
) {
    val stored by access.store.setup.collectAsState()
    val shared = access.shared
    val noHost = remember { MutableStateFlow(HostVoiceState()) }
    val host by (shared?.state ?: noHost).collectAsState()
    // Reads the shared setup and learns whether this device may change it (a check that sends no audio or text).
    LaunchedEffect(shared) { shared?.learnAdmin() }
    val scope = rememberCoroutineScope()
    val form = remember(access) {
        val endpoint = stored.endpoint
        val names = VoiceNamesDraft(endpoint.transcriptionModel.value, endpoint.speechModel.value, endpoint.voice.value)
        VoiceForm(access, endpoint.baseUrl?.value.orEmpty(), stored.consented, names, scope)
    }
    val keySaved = stored.hasApiKey && access.store.keepsApiKey
    val header = SettingsHeader(
        VoiceSettingsKeys.SECTION,
        stringResource(Res.string.voice_settings_title),
        stringResource(Res.string.voice_settings_supporting),
    )
    VoiceSettingsLayout(header, modifier, providerPage) {
        PhoneSpeechRow(access, host.configured || stored.endpoint.baseUrl != null)
        val mode = voiceSettingsMode(stored, host)
        when (mode) {
            VoiceSettingsMode.SHARED -> SharedVoiceRows(access, host, stored, onSaved)
            VoiceSettingsMode.HOST_SETUP -> shared?.let { HostVoiceSetupRows(it, onSaved) }
            VoiceSettingsMode.LOCAL -> {
                VoiceAddressRows(form, keepsKey = access.store.keepsApiKey, keySaved = keySaved)
                VoiceLocalNameRows(access, form, stored)
                VoiceConsentRow(form)
            }
        }
        access.routing?.let { VoiceRoutingRows(it) }
        VoiceListeningRow(access, stored.listening)
        SpeechEngineRows(access.store, stored.listening == VoiceListening.SERVER)
        VoicePipelineRows(access, stored)
        VoiceInterruptRow(access, stored.interruptBySpeaking)
        access.speaker?.let { VoiceSpeakerRows(it) }
        if (mode == VoiceSettingsMode.LOCAL) {
            VoiceActionRow(form, keySaved, onSaved)
            form.outcome?.let { NoteRow(SettingsRow.Note(VoiceSettingsKeys.STATUS, SettingsStatus(stringResource(it.message), it.tone))) }
            VoiceShareRows(access, host, stored)
        }
    }
}

@Composable
private fun VoiceSettingsLayout(
    header: SettingsHeader,
    modifier: Modifier,
    providerPage: Boolean,
    content: @Composable SettingsScope.() -> Unit,
) {
    if (!providerPage) {
        SettingsSection(header, modifier, content)
        return
    }
    CompositionLocalProvider(LocalProviderSettingsRows provides true) {
        Column(
            modifier = modifier.verticalScroll(rememberScrollState())
                .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.md),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            header.supporting?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SettingsScope.content()
        }
    }
}

@Composable
private fun SettingsScope.VoiceAddressRows(form: VoiceForm, keepsKey: Boolean, keySaved: Boolean) {
    val problemText = form.problem?.let { stringResource(voiceErrorText(it)) }
    val urlRow = SettingsRow.Text(
        key = VoiceSettingsKeys.URL,
        title = stringResource(Res.string.voice_settings_url),
        placeholder = stringResource(Res.string.voice_settings_url_placeholder),
        supporting = stringResource(Res.string.voice_settings_url_help),
        problem = { problemText },
    )
    TextFieldRow(urlRow, form.url) { form.edit { url = it } }
    if (!keepsKey) return
    val keyRow = SettingsRow.Text(
        key = VoiceSettingsKeys.KEY,
        title = stringResource(Res.string.voice_settings_key),
        supporting = if (keySaved) stringResource(Res.string.voice_settings_key_saved) else null,
        secret = true,
    )
    TextFieldRow(keyRow, form.key) { form.edit { key = it } }
}

/**
 * This device's own server's models and voice, listed by asking the saved server directly with its
 * own key; edits are saved with Save. Shown once a server is saved (until then the defaults apply and
 * there is nothing to list).
 */
@Composable
private fun SettingsScope.VoiceLocalNameRows(access: VoiceSetupAccess, form: VoiceForm, stored: VoiceSetup) {
    val url = stored.endpoint.baseUrl?.value ?: return
    val fetch = access.catalog
    val source = if (fetch != null) SpeechCatalogSource { fetch(VoiceSetupDraft(url)) } else null
    val catalog = rememberVoiceCatalog(url to stored.hasApiKey, source)
    VoiceNameRows(form.names, catalog, host = false) { form.outcome = null }
}

@Composable
private fun SettingsScope.VoiceConsentRow(form: VoiceForm) {
    val row = SettingsRow.Toggle(
        key = VoiceSettingsKeys.CONSENT,
        title = stringResource(Res.string.voice_settings_consent),
        checked = form.consent,
        supporting = stringResource(Res.string.voice_settings_consent_help),
    ) { checked -> form.edit { consent = checked } }
    ToggleRow(row)
}

/**
 * Which ear voice mode listens with, the same choice on every client: Automatic (this device's own
 * recognition where it has one, else the speech server), this device only (said to be unavailable
 * where the device has none), or the speech server. Stored at once, from the next start.
 */
@Composable
private fun SettingsScope.VoiceListeningRow(access: VoiceSetupAccess, listening: VoiceListening) {
    val localHelp = if (access.localListening.available) {
        Res.string.voice_settings_listening_local_help
    } else {
        Res.string.voice_settings_listening_local_unavailable
    }
    val options = listOf(
        listeningOption(
            VoiceListening.AUTOMATIC,
            Res.string.voice_settings_listening_automatic,
            Res.string.voice_settings_listening_automatic_help,
        ),
        listeningOption(VoiceListening.LOCAL, Res.string.voice_settings_listening_local, localHelp),
        listeningOption(VoiceListening.SERVER, Res.string.voice_settings_listening_server, Res.string.voice_settings_listening_server_help),
    )
    val row = SettingsRow.Choice(
        key = VoiceSettingsKeys.LISTENING,
        title = stringResource(Res.string.voice_settings_listening),
        options = options,
        selected = listening.name,
        // The chosen option's own description: a pointer's segmented control shows only this line.
        supporting = options.first { it.key == listening.name }.description,
        onSelect = { picked -> access.store.setListening(VoiceListening.valueOf(picked)) },
    )
    ChoiceRow(row)
}

/**
 * Which pipeline sits behind voice mode, and the opt-in wake phrase: the same voice mode, only its engines
 * change. Both are stored at once, from the next start. The pipeline choice is offered where the host serves
 * the host-triage contract and this device has its own recogniser; the wake phrase where a wake engine runs.
 */
@Composable
private fun SettingsScope.VoicePipelineRows(access: VoiceSetupAccess, stored: VoiceSetup) {
    if (access.hostTurns != null && access.localListening.available) {
        val options = listOf(
            SettingsOption(
                VoicePipeline.CASCADE.name, stringResource(Res.string.voice_settings_pipeline_cascade),
                stringResource(Res.string.voice_settings_pipeline_cascade_help),
            ),
            SettingsOption(
                VoicePipeline.HOST_TRIAGE.name, stringResource(Res.string.voice_settings_pipeline_host),
                stringResource(Res.string.voice_settings_pipeline_host_help),
            ),
        )
        ChoiceRow(
            SettingsRow.Choice(
                key = VoiceSettingsKeys.PIPELINE,
                title = stringResource(Res.string.voice_settings_pipeline),
                options = options,
                selected = stored.pipeline.name,
                supporting = options.first { it.key == stored.pipeline.name }.description,
                onSelect = { picked ->
                    access.store.setPipelineAndWakeWord(VoicePipeline.valueOf(picked), access.store.setup.value.wakeWord)
                },
            ),
        )
    }
    if (access.wakeWords != null) {
        ToggleRow(
            SettingsRow.Toggle(
                key = VoiceSettingsKeys.WAKE_WORD,
                title = stringResource(Res.string.voice_settings_wake_word),
                checked = stored.wakeWord,
                supporting = stringResource(Res.string.voice_settings_wake_word_help),
            ) { checked -> access.store.setPipelineAndWakeWord(access.store.setup.value.pipeline, checked) },
        )
    }
}

@Composable
private fun listeningOption(value: VoiceListening, label: StringResource, help: StringResource): SettingsOption =
    SettingsOption(value.name, stringResource(label), stringResource(help))

/**
 * Whether speaking over a reply interrupts it. Where the microphone cancels its own echo it always
 * does, and this is only a note; elsewhere it is off by default (the replies would interrupt
 * themselves through the speakers) and the person can turn it on when they use headphones. It is
 * stored at once, apart from Save, and applies from the next start of voice mode.
 */
@Composable
private fun SettingsScope.VoiceInterruptRow(access: VoiceSetupAccess, enabled: Boolean) {
    if (access.echoCancelled) {
        val note = SettingsStatus(stringResource(Res.string.voice_settings_interrupt_builtin))
        NoteRow(SettingsRow.Note(VoiceSettingsKeys.INTERRUPT, note))
        return
    }
    val row = SettingsRow.Toggle(
        key = VoiceSettingsKeys.INTERRUPT,
        title = stringResource(Res.string.voice_settings_interrupt),
        checked = enabled,
        supporting = stringResource(Res.string.voice_settings_interrupt_help),
    ) { checked -> access.store.setInterruptBySpeaking(checked) }
    ToggleRow(row)
}

@Composable
private fun SettingsScope.VoiceActionRow(form: VoiceForm, keySaved: Boolean, onSaved: ((ready: Boolean) -> Unit)?) {
    val usable = form.problem == null
    val testLabel = stringResource(if (form.testing) Res.string.voice_settings_testing else Res.string.voice_settings_test)
    val saveLabel = stringResource(Res.string.voice_settings_save)
    val save = ActionButton(VoiceSettingsKeys.SAVE, saveLabel, { form.save(onSaved) }, primary = true, enabled = usable)
    val test = ActionButton(VoiceSettingsKeys.TEST, testLabel, form::test, enabled = usable && !form.testing)
    val removeLabel = stringResource(Res.string.voice_settings_key_remove)
    val remove = if (keySaved) ActionButton("voice-remove-key", removeLabel, form::removeKey) else null
    ActionRow("voice-actions", listOfNotNull(save, test, remove))
}

/**
 * The Voice section over the chat, where a press found the setup incomplete: a dialog on a
 * pointer, a sheet on touch. [onDone] hears whether a save left voice mode ready to start (false
 * when the person dismissed it).
 */
@Composable
internal fun VoiceSetupPane(access: VoiceSetupAccess, onDone: (ready: Boolean) -> Unit) {
    LettaPane(
        kind = LettaPaneKind.Modal,
        onDismiss = { onDone(false) },
        title = stringResource(Res.string.voice_setup_title),
        testTag = VoiceSettingsKeys.PANE,
    ) {
        VoiceSettingsSection(access, onSaved = { ready -> if (ready) onDone(true) })
    }
}

@Composable
private fun SettingsScope.PhoneSpeechRow(access: VoiceSetupAccess, server: Boolean) {
    val online = phoneNetwork() ?: return
    val override by access.store.phoneSpeech.collectAsState()
    val help = stringResource(Res.string.voice_phone_help)
    val network = online || access.localListening == LocalSpeechAvailability.PLATFORM_SERVICE
    val detail = if (network) "$help ${stringResource(Res.string.voice_phone_network)}" else help
    ToggleRow(
        SettingsRow.Toggle(
            key = "voice-phone",
            title = stringResource(Res.string.voice_phone_title),
            checked = override || !server,
            enabled = server,
            onChange = { access.store.phoneSelected = it },
        ),
    )
    NoteRow(SettingsRow.Note("voice-phone-help", SettingsStatus(detail)))
}
