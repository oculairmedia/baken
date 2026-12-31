package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectForm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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

    fun back() = current.update { it.back() }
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
            choices.value = ports.providers().also { check(it.isNotEmpty()) }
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
        withContext(NonCancellable) {
            if (saving.created == null && !create(saving)) return@withContext
            open()
        }
    }

    private suspend fun open() {
        if (attempt(Failure.OPEN) { ports.openChat(checkNotNull(current.value.created)) }) {
            current.update { it.copy(page = Page.FINISHED) }
            done()
        }
    }

    private suspend fun create(draft: FirstAgentDraft) = attempt(Failure.CREATE) {
        val id = ports.create(draft.name.trim(), checkNotNull(draft.model), draft.provider == null)
        current.update { it.copy(created = id) }
    }

    /** Never surface a provider exception: it can contain request fields. */
    private suspend fun attempt(reason: Failure, run: suspend () -> Unit): Boolean {
        if (!working.compareAndSet(false, true)) return false
        val before = current.value
        return try {
            run()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val page = if (before.page == Page.CREATING) Page.NAME else before.page
            current.compareAndSet(before, before.copy(page = page, failure = reason))
            false
        } finally {
            working.value = false
        }
    }
}
