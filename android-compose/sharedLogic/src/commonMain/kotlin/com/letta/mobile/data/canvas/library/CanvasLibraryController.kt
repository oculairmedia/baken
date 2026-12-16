package com.letta.mobile.data.canvas.library

import com.letta.mobile.data.canvas.CanvasArchiveStore
import com.letta.mobile.data.canvas.CanvasAcl
import com.letta.mobile.data.canvas.CanvasConversationOptions
import com.letta.mobile.data.canvas.CanvasCreateOptions
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.CanvasDocumentStore
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.InMemoryCanvasArchiveStore
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Shared canvas-library operations. Ordinary storage failures retain content and publish a retryable
 * error instead of escaping into the host's window scope. Cancellation and fatal errors propagate.
 * Retry reloads the library; it never repeats a potentially completed mutation.
 *
 * [actorId] must resolve the current trusted human principal from the owning composition. The
 * compatible constructor denies access; neither the selected agent nor a synthetic local user is an
 * authority. A known principal may read legacy documents without an ACL.
 */
class CanvasLibraryController(
    private val store: CanvasDocumentStore,
    private val scope: CoroutineScope,
    private val archive: CanvasArchiveStore = InMemoryCanvasArchiveStore(),
    private val options: CanvasConversationOptions = CanvasConversationOptions(),
    private val actorId: () -> String?,
) {
    /** Retains the previous constructor API while denying access until a trusted reader is bound. */
    constructor(
        store: CanvasDocumentStore,
        scope: CoroutineScope,
        archive: CanvasArchiveStore = InMemoryCanvasArchiveStore(),
        options: CanvasConversationOptions = CanvasConversationOptions(),
    ) : this(store, scope, archive, options, actorId = { null })

    private val mutableState = MutableStateFlow(CanvasLibraryState())
    /** Loaded boards remain available while a refresh is pending or fails. */
    val state = mutableState.asStateFlow()
    private val mutex = Mutex()
    private val refreshPending = Mutex()
    private var stateActor: String? = null
    private var selectionGeneration = 0L

    /** Reloads storage; concurrent requests share the current refresh. Success clears the notice. */
    fun refresh() {
        if (!refreshPending.tryLock()) return
        execute("refresh", {
            val actor = requireActor()
            val documents = store.listAll().filter { it.acl?.canRead(actor) != false }
            val archived = archive.archivedIds().intersect(documents.map { it.id }.toSet())
            check(actor == requireActor()) { "Canvas reader changed" }
            documents to archived
        }) { (documents, archived) ->
            mutableState.update { it.copy(documents = documents, archived = archived, hasLoaded = true, error = null) }
        }.invokeOnCompletion { refreshPending.unlock() }
    }

    private fun requireActor(): String = checkNotNull(actorId()?.takeIf { it.isNotBlank() }) {
        "Canvas reader is unavailable"
    }

    /** Archives or restores a board; a failure is visible and does not erase the loaded library. */
    fun setArchived(id: CanvasId, archived: Boolean) {
        execute("archive", {
            readableDocument(id)
            archive.setArchived(id, archived)
            archive.archivedIds().intersect(state.value.documents.map { it.id }.toSet())
        }) { ids -> mutableState.update { it.copy(archived = ids) } }
    }

    /** Rechecks the stored target before opening, and again before handing the session to the host. */
    fun open(id: CanvasId, onReady: (CanvasSession) -> Unit) {
        execute("open", {
            val actor = requireActor()
            readableDocument(id, actor)
            val session = checkNotNull(CanvasSession.open(store, id, options)) { "Canvas is unavailable" }
            readableDocument(id, actor)
            check(session.document.value?.acl?.canRead(requireActor()) != false) { "Canvas is unavailable" }
            session
        }, onReady)
    }

    /**
     * Resolves a freshly authorized semantic canvas ID without opening a session or writing a
     * default/conversation binding. The host owns saving the current editor before switching.
     */
    fun select(id: CanvasId, onSelected: (CanvasId) -> Unit) {
        val generation = ++selectionGeneration
        execute("select", { readableDocument(id).id }) { selected ->
            if (generation == selectionGeneration) onSelected(selected)
        }
    }

    /**
     * Resolves host binding -> agent default -> per-conversation creation, with no local fallback
     * for a failed or denied authority read. An unbound candidate must win a durable atomic bind
     * before mounting; the returned winner is freshly resolved and authorized even if it differs.
     * Existing bindings always take precedence and are never rewritten by default changes.
     */
    fun resolveConversation(
        conversationId: ConversationId,
        agentId: AgentId?,
        authority: CanvasMountAuthority,
        onReady: (CanvasSession) -> Unit,
    ) {
        val generation = ++selectionGeneration
        execute("resolve", {
            if (generation != selectionGeneration) return@execute null
            val actor = requireActor()
            val binding = authority.readBinding(conversationId)
            val winner = if (binding != null) binding else {
                val default = agentId?.let { authority.readDefault(it) }
                check(actor == requireActor()) { "Canvas reader changed" }
                if (generation != selectionGeneration) return@execute null
                val candidate = default ?: CanvasSession.getOrCreateForConversation(
                    store,
                    conversationId,
                    options.copy(agentId = agentId?.value),
                    acl = CanvasAcl(
                        ownerUserId = actor,
                        writerAgentIds = agentId?.let { setOf(it.value) }.orEmpty(),
                    ),
                ).canvasId
                readableDocument(candidate, actor)
                if (generation != selectionGeneration) return@execute null
                currentCoroutineContext().ensureActive()
                authority.bindIfAbsent(conversationId, candidate)
            }
            readableDocument(winner, actor)
            val target = checkNotNull(CanvasSession.open(store, winner, options)) { "Canvas is unavailable" }
            readableDocument(winner, actor)
            target
        }) { target -> if (target != null && generation == selectionGeneration) onReady(target) }
    }

    /** Explicit durable host default update, independent of selection and every existing mount. */
    fun setAgentDefault(
        agentId: AgentId,
        id: CanvasId,
        authority: CanvasMountAuthority,
        onSaved: () -> Unit,
    ) {
        execute("default", {
            val actor = requireActor()
            readableDocument(id, actor)
            authority.setDefault(agentId, id)
            readableDocument(id, actor)
        }) { onSaved() }
    }

    /**
     * Prepares an authorized target while retaining the mounted session. [prepareCurrent] drains
     * the editor's pending drawing; the session barrier then settles durable mutations. The target
     * and principal are checked again after both barriers. Only the latest queued choice reaches
     * [persistSelection], the host's durable binding action. Access is checked after acknowledgement
     * before [onReady] replaces the mount. Failure is reported in [state].
     *
     * This does not modify document ownership, conversation provenance or an agent default.
     */
    fun switchTo(
        id: CanvasId,
        current: CanvasSession?,
        prepareCurrent: suspend () -> Boolean,
        persistSelection: suspend (CanvasId) -> Unit,
        onReady: (CanvasSession) -> Unit,
    ) {
        val generation = ++selectionGeneration
        execute("switch", {
            val actor = requireActor()
            readableDocument(id, actor)
            val target = checkNotNull(CanvasSession.open(store, id, options)) { "Canvas is unavailable" }
            if (generation == selectionGeneration) {
                check(prepareCurrent()) { "Current canvas could not be saved" }
                current?.prepareSwitch()
                readableDocument(id, actor)
                check(target.document.value?.acl?.canRead(actor) != false) { "Canvas is unavailable" }
                if (generation == selectionGeneration) {
                    currentCoroutineContext().ensureActive()
                    // Acknowledging the binding and installing its session are one completion.
                    withContext(NonCancellable) {
                        persistSelection(id)
                        readableDocument(id, actor)
                        if (generation == selectionGeneration) onReady(target)
                    }
                }
            }
        }) { }
    }

    private suspend fun readableDocument(id: CanvasId, actor: String = requireActor()): CanvasDocument {
        val document = store.get(id)
        check(actor == requireActor()) { "Canvas reader changed" }
        val readable = document != null && document.id == id && document.acl?.canRead(actor) != false
        if (!readable) mutableState.update {
            it.copy(documents = it.documents.filterNot { doc -> doc.id == id }, archived = it.archived - id)
        }
        check(readable) { "Canvas is unavailable" }
        return checkNotNull(document)
    }

    /** Creates a board using the host's injected sync bindings; refresh retry never creates another. */
    fun createNew(agentId: AgentId?, onReady: (CanvasSession) -> Unit) {
        execute("create", {
            val actor = requireActor()
            val ordinal = store.listAll().count { it.acl?.canRead(actor) != false } + 1
            check(actor == requireActor()) { "Canvas reader changed" }
            CanvasSession.create(store, CanvasCreateOptions(
                title = "Canvas $ordinal",
                agentId = agentId?.value,
                opLog = options.opLog,
                syncTransport = options.syncTransport,
                clock = options.clock,
                acl = CanvasAcl(ownerUserId = actor, writerAgentIds = agentId?.let { setOf(it.value) }.orEmpty()),
            ))
        }) { session ->
            onReady(session)
            refresh()
        }
    }

    private fun <T> execute(operation: String, task: suspend () -> T, onSuccess: (T) -> Unit): Job = scope.launch {
        mutex.withLock {
            val actor = actorId()?.takeIf { it.isNotBlank() }
            mutableState.update {
                if (stateActor != actor) CanvasLibraryState(isLoading = true) else it.copy(isLoading = true)
            }
            stateActor = actor
            try {
                val result = runCatchingCancellable {
                    requireActor()
                    task().also { check(actor == requireActor()) { "Canvas reader changed" } }
                }
                currentCoroutineContext().ensureActive()
                result.fold(onSuccess = onSuccess, onFailure = { error ->
                    if (error !is Exception) throw error
                    Telemetry.error("CanvasLibrary", "operationFailed", error, "operation" to operation)
                    mutableState.update {
                        it.copy(error = if (operation == "switch") {
                            "Canvas could not be selected or saved. The current canvas is still open. Retry loading the library."
                        } else "Canvas is unavailable or access could not be verified. Retry loading the library.")
                    }
                })
            } finally {
                mutableState.update {
                    if (actor != actorId()?.takeIf { id -> id.isNotBlank() }) {
                        CanvasLibraryState(error = "Canvas reader changed. Retry loading the library.")
                    } else it.copy(isLoading = false)
                }
            }
        }
    }
}
