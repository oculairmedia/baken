package com.letta.mobile.data.canvas

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runtime session managing a [CanvasDocument] with multi-writer op-log support.
 *
 * Owns revision sequencing, in-memory state projection, op log append, and persistence synchronization.
 * Pure Kotlin Multiplatform domain logic in :sharedLogic, decoupled from any Compose UI.
 */
class CanvasSession(
    val canvasId: CanvasId,
    private val store: CanvasDocumentStore,
    val opLog: CanvasOpLog = InMemoryCanvasOpLog(),
    val syncTransport: CanvasSyncTransport? = null,
    private val clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private val _document = MutableStateFlow<CanvasDocument?>(null)
    val document: StateFlow<CanvasDocument?> = _document.asStateFlow()

    /** Guarded by [mutex]; every read and every bump happens with the lock held. */
    private var lamportClock: Long = 0L

    private fun nextLamport(): Long = ++lamportClock

    private fun observeLamport(op: CanvasOp) {
        if (op.lamport > lamportClock) lamportClock = op.lamport
    }

    private suspend fun currentDoc(): CanvasDocument =
        _document.value ?: store.get(canvasId) ?: CanvasDocument(
            id = canvasId,
            title = "Untitled Canvas",
            revision = 0L,
            sceneJson = "",
            updatedAtEpochMs = clock(),
        )

    private suspend fun commitUpdate(updated: CanvasDocument): CanvasDocument {
        store.upsert(updated)
        _document.value = updated
        return updated
    }

    private suspend fun commitScene(sceneJson: String): CanvasDocument {
        val current = currentDoc()
        return commitUpdate(
            current.copy(
                revision = current.revision + 1L,
                sceneJson = sceneJson,
                updatedAtEpochMs = clock(),
            )
        )
    }

    /**
     * Appends, projects and commits [ops]. Callers hold [mutex]; the ops that still owe peers a
     * publish come back rather than going out from here, because [publish] is a network write for
     * the Iroh transport and holding the session lock across it blocks every local edit on a remote
     * peer. Worse, this session subscribes to the canvas it publishes to, so its own ops return to
     * [applyRemote], which wants this same lock - once a full buffer makes `emit` suspend, the
     * publisher is holding the lock the collector needs.
     */
    private suspend fun applyLocked(ops: List<CanvasOp>, isRemote: Boolean): Applied {
        val accepted = mutableListOf<CanvasOp>()
        for (op in ops) {
            if (isRemote && opLog.has(canvasId, op.opId)) continue
            opLog.append(canvasId, op)
            observeLamport(op)
            accepted += op
        }
        if (accepted.isEmpty()) return Applied(null, emptyList())
        val projected = CanvasOpProjector.project(currentDoc().sceneJson, accepted)
        val updated = commitScene(projected)
        return Applied(updated, if (isRemote) emptyList() else accepted)
    }

    private data class Applied(val document: CanvasDocument?, val toPublish: List<CanvasOp>)

    private suspend fun publish(ops: List<CanvasOp>) {
        val transport = syncTransport ?: return
        for (op in ops) transport.publish(canvasId, op)
    }

    /**
     * Loads the document from [store] into memory and updates [document] state.
     */
    suspend fun load(): CanvasDocument? = mutex.withLock {
        val loaded = store.get(canvasId)
        _document.value = loaded
        loaded
    }

    /**
     * Current scene JSON or empty string if uninitialized.
     */
    fun sceneJsonOrEmpty(): String = _document.value?.sceneJson.orEmpty()

    /**
     * Replaces the whole scene, as a [CanvasOp.ReplaceSceneOp] so it reaches the op log and the
     * other peers. It used to commit straight to the document, which meant an agent's
     * `canvas.replace_scene` changed this client and nothing else: no op was logged and nothing was
     * published, so every other peer kept the old scene until something unrelated resynced them.
     */
    suspend fun saveScene(sceneJson: String): CanvasDocument = replaceScene(sceneJson, LOCAL_ACTOR)

    /** An agent-driven scene replacement; see [saveScene]. */
    suspend fun applyAgentReplace(sceneJson: String, actorId: String = AGENT_ACTOR): CanvasDocument =
        replaceScene(sceneJson, actorId)

    private suspend fun replaceScene(sceneJson: String, actorId: String): CanvasDocument {
        val applied = mutex.withLock {
            applyLocked(
                listOf(
                    CanvasOp.ReplaceSceneOp(
                        opId = CanvasOpDiffer.generateOpId("replace"),
                        actorId = actorId,
                        lamport = nextLamport(),
                        sceneJson = sceneJson,
                    ),
                ),
                isRemote = false,
            )
        }
        publish(applied.toPublish)
        return checkNotNull(applied.document) { "a replace always produces a document" }
    }

    /**
     * Applies a single locally-generated [CanvasOp], appends to [opLog], projects state,
     * updates persistence, and publishes to [syncTransport].
     */
    suspend fun applyLocal(op: CanvasOp): CanvasDocument {
        val applied = mutex.withLock { applyLocked(listOf(op), isRemote = false) }
        publish(applied.toPublish)
        return checkNotNull(applied.document) { "a local op always produces a document" }
    }

    /**
     * Applies a remote [CanvasOp], ignoring one already in [opLog], and returns null when there was
     * nothing new to apply.
     */
    suspend fun applyRemote(op: CanvasOp): CanvasDocument? =
        mutex.withLock { applyLocked(listOf(op), isRemote = true) }.document

    /**
     * Applies a sequence of operations as a single revision bump.
     */
    suspend fun applyOps(ops: List<CanvasOp>, isRemote: Boolean = false): CanvasDocument {
        val applied = mutex.withLock { applyLocked(ops, isRemote) }
        publish(applied.toPublish)
        return applied.document ?: mutex.withLock { currentDoc() }
    }

    /**
     * Diffs [newJson] against the current scene and applies the result.
     *
     * The read, the diff and the apply are one critical section. Reading the scene and diffing
     * against it outside the lock is check-then-act: two callers - the 500 ms autosave runs on
     * Dispatchers.Default while remote ops arrive - both diff against the same base, and the second
     * op set describes a scene that no longer exists. The lamport allocation moved in with it; it
     * was an unsynchronized read-modify-write on a plain Long, so two callers could mint the same
     * timestamp and then feed it to the tiebreak that decides who wins.
     */
    suspend fun applyLocalScene(newJson: String, actorId: String = LOCAL_ACTOR): List<CanvasOp> {
        val generated: List<CanvasOp>
        val applied: Applied
        mutex.withLock {
            val current = _document.value?.sceneJson.orEmpty()
            if (newJson == current) return emptyList()
            generated = CanvasOpDiffer.diff(
                oldSceneJson = current,
                newSceneJson = newJson,
                actorId = actorId,
                lamportSupplier = { nextLamport() },
            )
            if (generated.isEmpty()) return emptyList()
            applied = applyLocked(generated, isRemote = false)
        }
        publish(applied.toPublish)
        return generated
    }

    /**
     * Starts listening for remote ops on [syncTransport] and projecting them.
     */
    fun startSync(scope: CoroutineScope): Job? {
        val transport = syncTransport ?: return null
        return scope.launch {
            transport.subscribe(canvasId).collect { remoteOp ->
                applyRemote(remoteOp)
            }
        }
    }

    /**
     * Updates document title.
     */
    suspend fun updateTitle(newTitle: String): CanvasDocument = mutex.withLock {
        val current = currentDoc()
        commitUpdate(
            current.copy(
                title = newTitle,
                updatedAtEpochMs = clock(),
            )
        )
    }

    companion object {
        /** Attribution for edits this client made itself, as opposed to an agent's. */
        const val LOCAL_ACTOR = "local_user"
        const val AGENT_ACTOR = "agent"

        /**
         * Creates a new [CanvasDocument] in [store] and returns an initialized [CanvasSession].
         */
        suspend fun create(
            store: CanvasDocumentStore,
            title: String = "Untitled Canvas",
            conversationId: String? = null,
            agentId: String? = null,
            canvasId: CanvasId = CanvasId("canvas-${kotlin.time.Clock.System.now().toEpochMilliseconds()}-${(1000..9999).random()}"),
            initialSceneJson: String = "",
            opLog: CanvasOpLog = InMemoryCanvasOpLog(),
            syncTransport: CanvasSyncTransport? = null,
            clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
        ): CanvasSession {
            val doc = CanvasDocument(
                id = canvasId,
                agentId = agentId,
                conversationId = conversationId,
                title = title,
                revision = 1L,
                sceneJson = initialSceneJson,
                updatedAtEpochMs = clock(),
            )
            store.upsert(doc)
            val session = CanvasSession(
                canvasId = canvasId,
                store = store,
                opLog = opLog,
                syncTransport = syncTransport,
                clock = clock,
            )
            session._document.value = doc
            return session
        }

        /**
         * Resolves an existing session for [conversationId], or creates a new one if none exists.
         */
        suspend fun getOrCreateForConversation(
            store: CanvasDocumentStore,
            conversationId: String,
            agentId: String? = null,
            title: String = "Conversation Canvas",
            opLog: CanvasOpLog = InMemoryCanvasOpLog(),
            syncTransport: CanvasSyncTransport? = null,
            clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
        ): CanvasSession {
            val existing = store.getForConversation(conversationId)
            return if (existing != null) {
                val session = CanvasSession(
                    canvasId = existing.id,
                    store = store,
                    opLog = opLog,
                    syncTransport = syncTransport,
                    clock = clock,
                )
                session._document.value = existing
                session
            } else {
                create(
                    store = store,
                    title = title,
                    conversationId = conversationId,
                    agentId = agentId,
                    opLog = opLog,
                    syncTransport = syncTransport,
                    clock = clock,
                )
            }
        }
    }
}
