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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Coordinates cancellable discovery and recoverable creation across setup pages. */
class FirstAgentJourney(private val ports: FirstAgentPorts, private val done: () -> Unit) {
    private val current = MutableStateFlow(FirstAgentDraft())
    /** Non-secret page state displayed by setup. */
    val draft = current.asStateFlow()
    private val choices = MutableStateFlow<List<ConnectableProvider>>(emptyList())
    /** Connected and connectable providers available on this platform. */
    val providers = choices.asStateFlow()
    private val catalog = MutableStateFlow<List<SetUpModel>>(emptyList())
    /** Current provider model choices. */
    val models = catalog.asStateFlow()
    private val working = MutableStateFlow(false)
    /** Whether a setup operation owns the journey. */
    val busy = working.asStateFlow()

    private var request: Job? = null
    private val serial = Mutex()
    private var outstanding = 0

    /** Cancel a pending read and return to the preceding page. */
    fun back() {
        val draft = current.value
        if (draft.committing || draft.created != null) return
        request?.cancel()
        current.update { if (it.page == Page.CREATING) it.copy(page = Page.NAME) else it.back() }
    }
    /** Change the proposed name before creation. */
    fun rename(name: String) = current.update { if (it.committing) it else it.copy(name = name) }
    /** Select a model that is ready to run. */
    fun select(choice: SetUpModel) {
        if (!busy.value) current.update { it.select(choice) }
    }
    /** Open the on-device catalog. */
    fun local() = current.update { it.modelsFrom(null) }

    /** Refresh available device downloads. */
    suspend fun refresh(local: SetUpModels) {
        current.update { it.copy(failure = null) }
        attempt(Failure.MODELS) { local.refresh() }
    }

    /** List supported login options. */
    suspend fun listProviders() {
        current.update { it.copy(page = Page.PROVIDERS, failure = null) }
        attempt(Failure.PROVIDERS) {
            val all = ports.providers()
            currentCoroutineContext().ensureActive()
            val lists = ProviderSettingsLists.of(all)
            val accounts = lists.accounts.filter { it.connectMethodOn(ports.supportsSignIn) == ProviderConnectMethod.SIGN_IN }
            choices.value = lists.connected + accounts + lists.other
            current.update { it.copy(moreProviders = choices.value.size < all.distinctBy { provider -> provider.id }.size) }
            check(all.isNotEmpty())
        }
    }

    /** Save the login and load its catalog. */
    suspend fun connect(form: ProviderConnectForm) {
        if (!form.canSubmit) return
        val accepted = attempt(Failure.CONNECT) { ports.connect(form.toRequest()) }
        if (accepted) connected(form.provider.id)
    }

    /** Load models after login or resume. */
    suspend fun connected(id: String) {
        catalog.value = emptyList()
        current.update { it.modelsFrom(id) }
        attempt(Failure.MODELS) {
            val models = ports.models(id)
            currentCoroutineContext().ensureActive()
            catalog.value = models.also { check(it.isNotEmpty()) }
        }
    }

    internal suspend fun restore(id: ca.oculair.baken.data.model.AgentId) {
        current.value = FirstAgentDraft(page = Page.CREATING, created = id)
        withContext(NonCancellable) { open() }
    }

    /** Create once, or retry opening an agent already created. */
    suspend fun submit() {
        if (working.value) return
        val before = current.value
        val saving = before.submitting() ?: return
        if (!current.compareAndSet(before, saving)) return
        if (saving.created == null && !create(saving)) return
        withContext(NonCancellable) { open() }
    }

    /** Leave a failed chat opening without creating a second agent. */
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
        val id = runCatching {
            ports.create(draft.name.trim(), checkNotNull(draft.model), draft.provider == null) {
                request?.ensureActive()
                current.update { it.copy(committing = true) }
            }
        }.getOrElse { cause ->
            if (cause !is Exception || cause is CancellationException || !current.value.committing) throw cause
            withContext(NonCancellable) {
                val recovered = ports.pendingChat()
                if (recovered == null) current.update { it.copy(committing = false) }
                recovered ?: throw cause
            }
        }
        current.update { it.copy(created = id, committing = false) }
    }

    /** A replacement waits for the old request to unwind, even when a blocking copy ignores cancellation. */
    private suspend fun attempt(reason: Failure, run: suspend () -> Unit): Boolean = coroutineScope {
        val write = reason == Failure.CREATE || reason == Failure.OPEN
        if (working.value && (write || current.value.committing)) return@coroutineScope false
        val owner = coroutineContext[Job]
        val previous = request
        request = owner
        outstanding++
        working.value = true
        previous?.cancel()
        try {
            serial.withLock {
                ensureActive()
                perform(reason, run)
            }
        } finally {
            if (request === owner) request = null
            outstanding--
            working.value = outstanding != 0
        }
    }

    /** Never surface a provider exception: it can contain request fields. */
    private suspend fun perform(reason: Failure, run: suspend () -> Unit): Boolean {
        val before = current.value
        return try {
            run()
            currentCoroutineContext().ensureActive()
            true
        } catch (cancelled: CancellationException) {
            if (before.page == Page.CREATING && current.value.page == Page.CREATING) {
                current.update { it.copy(page = Page.NAME, failure = reason, committing = false) }
            }
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            val page = if (before.page == Page.CREATING) Page.NAME else before.page
            current.update { it.copy(page = page, failure = reason) }
            false
        }
    }
}
