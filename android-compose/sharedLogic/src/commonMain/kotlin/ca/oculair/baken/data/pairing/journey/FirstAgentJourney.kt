package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectForm
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectMethod
import ca.oculair.baken.data.repository.modelcontrol.ProviderSettingsLists
import ca.oculair.baken.data.repository.modelcontrol.connectMethodOn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

class FirstAgentJourney(private val ports: FirstAgentPorts, private val done: () -> Unit) {
    private val current = MutableStateFlow(FirstAgentDraft())
    val draft = current.asStateFlow()
    private val choices = MutableStateFlow<List<ConnectableProvider>>(emptyList())
    val providers = choices.asStateFlow()
    private val catalog = MutableStateFlow<List<SetUpModel>>(emptyList())
    val models = catalog.asStateFlow()
    private val working = MutableStateFlow(false)
    val busy = working.asStateFlow()

    private var request: Job? = null

    fun back() {
        val draft = current.value
        if (draft.committing || draft.created != null) return
        request?.cancel()
        current.update { if (it.page == Page.CREATING) it.copy(page = Page.NAME) else it.back() }
    }
    fun rename(name: String) = current.update { it.copy(name = name) }
    fun select(choice: SetUpModel) {
        if (!busy.value) current.update { it.select(choice) }
    }
    fun local() = current.update { it.modelsFrom(null) }

    suspend fun refresh(local: SetUpModels) {
        current.update { it.copy(failure = null) }
        attempt(Failure.MODELS) { local.refresh() }
    }

    suspend fun listProviders() {
        current.update { it.copy(page = Page.PROVIDERS, failure = null) }
        attempt(Failure.PROVIDERS) {
            val all = ports.providers()
            val lists = ProviderSettingsLists.of(all)
            val accounts = lists.accounts.filter { it.connectMethodOn(ports.supportsSignIn) == ProviderConnectMethod.SIGN_IN }
            choices.value = lists.connected + accounts + lists.other
            current.update { it.copy(moreProviders = choices.value.size < all.distinctBy { provider -> provider.id }.size) }
            check(all.isNotEmpty())
        }
    }

    suspend fun connect(form: ProviderConnectForm) {
        if (!form.canSubmit) return
        val accepted = attempt(Failure.CONNECT) { ports.connect(form.toRequest()) }
        if (accepted) connected(form.provider.id)
    }

    suspend fun connected(id: String) {
        catalog.value = emptyList()
        current.update { it.modelsFrom(id) }
        attempt(Failure.MODELS) {
            catalog.value = ports.models(id).also { check(it.isNotEmpty()) }
        }
    }

    suspend fun restore(id: ca.oculair.baken.data.model.AgentId) {
        current.value = FirstAgentDraft(page = Page.CREATING, created = id)
        withContext(NonCancellable) { open() }
    }

    suspend fun submit() {
        val before = current.value
        val saving = before.submitting() ?: return
        if (!current.compareAndSet(before, saving)) return
        if (saving.created == null && !create(saving)) return
        withContext(NonCancellable) { open() }
    }

    suspend fun goHome() {
        val before = current.value
        if (before.created == null || before.failure != Failure.OPEN) return
        if (!current.compareAndSet(before, before.copy(page = Page.CREATING, failure = null))) return
        withContext(NonCancellable) { open(home = true) }
    }

    private suspend fun open(home: Boolean = false) {
        val id = checkNotNull(current.value.created)
        if (attempt(Failure.OPEN) { if (home) ports.goHome(id) else ports.openChat(id) }) {
            current.update { it.copy(page = Page.FINISHED) }
            done()
        }
    }

    private suspend fun create(draft: FirstAgentDraft) = attempt(Failure.CREATE) {
        val id = ports.create(draft.name.trim(), checkNotNull(draft.model), draft.provider == null) {
            request?.ensureActive()
            current.update { it.copy(committing = true) }
        }
        current.update { it.copy(created = id, committing = false) }
    }

    /** Never surface a provider exception: it can contain request fields. */
    private suspend fun attempt(reason: Failure, run: suspend () -> Unit): Boolean {
        if (!working.compareAndSet(false, true)) return false
        val before = current.value
        return try {
            coroutineScope {
                request = coroutineContext[Job]
                run()
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val page = if (before.page == Page.CREATING) Page.NAME else before.page
            current.update { it.copy(page = page, failure = reason, committing = false) }
            false
        } finally {
            request = null
            working.value = false
        }
    }
}
