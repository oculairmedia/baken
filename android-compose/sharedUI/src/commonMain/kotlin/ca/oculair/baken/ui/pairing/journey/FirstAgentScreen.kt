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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FirstAgentScreen(agent: FirstAgentJourney, ports: FirstAgentPorts, local: SetUpModels?, leave: () -> Unit) {
    val draft by agent.draft.collectAsState()
    val busy by agent.busy.collectAsState()
    val scope = rememberCoroutineScope()
    FirstOpenPage {
        draft.failure?.let { Hint(it.message()) }
        when (draft.page) {
            Page.SOURCE -> ModelSource(local, agent::local) { scope.launch { agent.listProviders() } }
            Page.PROVIDERS -> Providers(agent, ports, busy)
            Page.MODELS -> Models(agent, draft, local, busy)
            Page.NAME -> NameAgent(agent, draft)
            Page.CREATING, Page.FINISHED -> Heading(Copy(FirstOpenStrings.CREATING))
        }
        if (!busy && draft.created == null) {
            QuietAction(Action(FirstOpenStrings.BACK, FirstOpenTags.BACK) {
                when (draft.page) {
                    Page.SOURCE -> leave()
                    Page.MODELS -> if (draft.provider == null) agent.back() else scope.launch { agent.listProviders() }
                    else -> agent.back()
                }
            })
        }
    }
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
private fun Providers(agent: FirstAgentJourney, ports: FirstAgentPorts, busy: Boolean) {
    val scope = rememberCoroutineScope()
    val oauth = remember(ports) { ports.signIn(scope) }
    val state = oauth?.state?.collectAsState()?.value
    var form by remember { mutableStateOf<ProviderConnectForm?>(null) }
    Heading(Copy(FirstOpenStrings.PROVIDER))
    if (busy) Hint(FirstOpenStrings.LOADING)
    val providers by agent.providers.collectAsState()
    providers.forEach { provider ->
        SecondaryAction(Action(provider.displayName, "setup_${provider.id}", !busy) {
            when {
                provider.isConnected -> scope.launch { agent.connected(provider.id) }
                provider.isOauth -> oauth?.start(provider)
                else -> form = ProviderConnectForm(provider)
            }
        })
    }
    if (!busy && providers.isEmpty()) Retry { scope.launch { agent.listProviders() } }
    form?.let { active ->
        ProviderConnectDialog(active, busy, ProviderFormActions({ form = it }, {
            form = null
            scope.launch { agent.connect(active) }
        }, { form = null }))
    }
    if (state is ProviderSignInState.Connected) {
        LaunchedEffect(state) { agent.connected(state.provider.id) }
    } else if (state != null && state != ProviderSignInState.Idle) {
        ProviderSignInDialog(state, ProviderSignInActions.bind(oauth))
    }
}

@Composable
private fun Models(agent: FirstAgentJourney, draft: FirstAgentDraft, local: SetUpModels?, busy: Boolean) {
    val scope = rememberCoroutineScope()
    val provider = draft.provider
    Heading(Copy(FirstOpenStrings.PICK))
    if (busy) Hint(FirstOpenStrings.LOADING)
    if (provider != null) {
        if (draft.failure != null) Retry { scope.launch { agent.connected(provider) } }
        val models by agent.models.collectAsState()
        models.forEach { SecondaryAction(Action(it.name, "setup_model_${it.id}") { agent.select(it) }) }
    } else if (local != null) {
        DeviceModels(agent, local, busy, draft.failure)
    }
}

@Composable
private fun DeviceModels(agent: FirstAgentJourney, local: SetUpModels, busy: Boolean, failure: Failure?) {
    val models by local.models.collectAsState()
    val scope = rememberCoroutineScope()
    if (models.isEmpty() && !busy) {
        if (failure == null) Hint(FirstOpenStrings.MODEL_NONE)
        Retry { scope.launch { agent.refresh(local) } }
    }
    models.forEach { ModelRow(it, ModelActions(local::download, agent::select)) }
}

@Composable
private fun NameAgent(agent: FirstAgentJourney, draft: FirstAgentDraft) {
    val scope = rememberCoroutineScope()
    Heading(Copy(FirstOpenStrings.NAME_AGENT, draft.model?.name))
    if (draft.created == null) {
        LabelledField(Copy(FirstOpenStrings.AGENT_NAME), FieldState(draft.name, agent::rename), Modifier.testTag("setup_name"))
    }
    val label = if (draft.failure == null) FirstOpenStrings.CREATE else FirstOpenStrings.RETRY
    PrimaryAction(Action(label, "setup_create", draft.name.isNotBlank()) { scope.launch { agent.submit() } })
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
