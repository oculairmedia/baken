package ca.oculair.baken.ui.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.pairing.journey.DevicePath
import ca.oculair.baken.data.pairing.journey.DeviceStage
import ca.oculair.baken.data.pairing.journey.FirstAgentDraft
import ca.oculair.baken.data.pairing.journey.FirstAgentJourney
import ca.oculair.baken.data.pairing.journey.FirstAgentPorts
import ca.oculair.baken.data.pairing.journey.SetUpModels
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectForm
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInState
import ca.oculair.baken.ui.modelcontrol.ProviderConnectDialog
import ca.oculair.baken.ui.modelcontrol.ProviderFormActions
import ca.oculair.baken.ui.modelcontrol.ProviderSignInActions
import ca.oculair.baken.ui.modelcontrol.ProviderSignInDialog
import ca.oculair.baken.ui.host.SystemBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun FirstAgentScreen(
    agent: FirstAgentJourney,
    ports: FirstAgentPorts,
    local: SetUpModels?,
    scope: CoroutineScope = rememberCoroutineScope(),
    registerBack: @Composable (() -> Unit) -> Unit = { action -> SystemBackHandler(enabled = true, onBack = action) },
    leave: () -> Unit,
) {
    val draft by agent.draft.collectAsState()
    val busy by agent.busy.collectAsState()
    val path = remember(agent) { DevicePath() }
    val back: () -> Unit = {
        if (path.stage.value == DeviceStage.OFFER) setupBack(agent, scope, leave)
        else path.back()?.let { local?.cancel(it) }
    }
    registerBack(back)
    FirstOpenPage {
        draft.failure?.let { Hint(if (draft.committing) FirstOpenStrings.UNKNOWN_CREATE else it.message()) }
        when (draft.page) {
            Page.SOURCE -> ModelSource(local, agent::local) { scope.launch { agent.listProviders() } }
            Page.PROVIDERS -> Providers(agent, ports, scope)
            Page.MODELS -> Models(agent, draft, local, busy, path)
            Page.NAME -> NameAgent(agent, draft, scope)
            Page.CREATING, Page.FINISHED -> Heading(Copy(draft.progressText()))
        }
        if (draft.canGoBack) QuietAction(Action(FirstOpenStrings.BACK, FirstOpenTags.BACK, onClick = back))
    }
}

private val FirstAgentDraft.canGoBack: Boolean get() = !committing && created == null

/** Both the Android callback and the button can outlive the page which registered them. */
private fun setupBack(agent: FirstAgentJourney, scope: CoroutineScope, leave: () -> Unit) {
    val draft = agent.draft.value
    if (!draft.canGoBack) return
    when {
        draft.page == Page.SOURCE -> leave()
        agent.busy.value -> agent.back()
        draft.page == Page.MODELS && draft.provider != null -> scope.launch { agent.listProviders() }
        else -> agent.back()
    }
}

private fun FirstAgentDraft.progressText() = when {
    created != null -> FirstOpenStrings.CREATING
    committing -> FirstOpenStrings.SAVING
    else -> FirstOpenStrings.PREPARING
}

@Composable
private fun ModelSource(local: SetUpModels?, choose: () -> Unit, listProviders: () -> Unit) {
    Heading(Copy(FirstOpenStrings.THINK))
    PrimaryAction(Action(FirstOpenStrings.PROVIDER, "setup_provider", onClick = listProviders))
    if (local == null) return
    // This optional catalog must never occupy the provider journey's busy or error state.
    LaunchedEffect(local) {
        try {
            local.refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Without a catalog, only offer the provider path.
        }
    }
    val choices by local.models.collectAsState()
    if (choices.isNotEmpty()) SecondaryAction(Action(FirstOpenStrings.LOCAL, "setup_local", onClick = choose))
}

@Composable
private fun Providers(agent: FirstAgentJourney, ports: FirstAgentPorts, scope: CoroutineScope) {
    val busy by agent.busy.collectAsState()
    val draft by agent.draft.collectAsState()
    val loginScope = rememberCoroutineScope()
    val oauth = remember(ports) { ports.signIn(loginScope) }
    val state = oauth?.state?.collectAsState()?.value
    var form by remember { mutableStateOf<ProviderConnectForm?>(null) }
    Heading(Copy(FirstOpenStrings.PROVIDER))
    if (busy) {
        Hint(FirstOpenStrings.PREPARING)
        return
    }
    val providers by agent.providers.collectAsState()
    SetupProviderPicker(providers) { provider ->
        when {
            provider.isConnected -> scope.launch { agent.connected(provider.id) }
            provider.isOauth -> oauth?.start(provider)
            else -> form = ProviderConnectForm(provider)
        }
    }
    if (draft.moreProviders) Hint(FirstOpenStrings.MORE_PROVIDERS)
    if (providers.isEmpty()) {
        if (draft.failure == null) Hint(FirstOpenStrings.NO_PROVIDERS)
        Retry { scope.launch { agent.listProviders() } }
    }
    form?.let { active ->
        ProviderConnectDialog(active, busy, ProviderFormActions({ form = it }, {
            form = null
            scope.launch { agent.connect(active) }
        }, { form = null }))
    }
    if (state is ProviderSignInState.Connected) {
        LaunchedEffect(state) { scope.launch { agent.connected(state.provider.id) } }
    } else if (state != null && state != ProviderSignInState.Idle) {
        ProviderSignInDialog(state, ProviderSignInActions.bind(oauth))
    }
}

@Composable
private fun Models(agent: FirstAgentJourney, draft: FirstAgentDraft, local: SetUpModels?, busy: Boolean, path: DevicePath) {
    val scope = rememberCoroutineScope()
    val provider = draft.provider
    if (provider != null) Heading(Copy(FirstOpenStrings.PICK))
    if (busy) Hint(FirstOpenStrings.PREPARING)
    if (provider != null) {
        if (draft.failure != null) Retry { scope.launch { agent.connected(provider) } }
        val models by agent.models.collectAsState()
        if (models.isNotEmpty()) SetupModelPicker(models, agent::select)
    } else if (local != null) {
        DeviceModels(agent, local, busy, draft.failure, path)
    }
}

@Composable
private fun DeviceModels(agent: FirstAgentJourney, local: SetUpModels, busy: Boolean, failure: Failure?, path: DevicePath) {
    val models by local.models.collectAsState()
    val scope = rememberCoroutineScope()
    if (models.isEmpty() && !busy) {
        if (failure == null) Hint(FirstOpenStrings.MODEL_NONE)
        Retry { scope.launch { agent.refresh(local) } }
    }
    if (models.isNotEmpty()) DeviceOffer(agent, local, path, models)
}

@Composable
private fun NameAgent(agent: FirstAgentJourney, draft: FirstAgentDraft, scope: CoroutineScope) {
    if (draft.created == null && !draft.committing) {
        Heading(Copy(FirstOpenStrings.NAME_AGENT, draft.model?.name))
        if (draft.provider != null) Hint(FirstOpenStrings.VERIFY_ON_SEND)
        LabelledField(Copy(FirstOpenStrings.AGENT_NAME), FieldState(draft.name, agent::rename), Modifier.testTag("setup_name"))
    }
    val label = if (draft.failure == null) FirstOpenStrings.CREATE else FirstOpenStrings.RETRY
    val busy by agent.busy.collectAsState()
    PrimaryAction(Action(label, "setup_create", !busy && draft.name.isNotBlank()) { scope.launch { agent.submit() } })
    if (draft.created != null) {
        SecondaryAction(Action(FirstOpenStrings.GO_HOME, "setup_home") { scope.launch { agent.goHome() } })
    }
}

@Composable
private fun Retry(click: () -> Unit) = SecondaryAction(Action(FirstOpenStrings.RETRY, "setup_retry", onClick = click))

private fun Failure.message() = when (this) {
    Failure.PROVIDERS -> FirstOpenStrings.NO_PROVIDERS
    Failure.CONNECT -> FirstOpenStrings.REJECTED
    Failure.MODELS -> FirstOpenStrings.NO_MODELS
    Failure.CREATE -> FirstOpenStrings.NOT_CREATED
    Failure.OPEN -> FirstOpenStrings.NOT_OPEN
}
