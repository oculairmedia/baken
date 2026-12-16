package com.letta.mobile.data.canvas.library

import com.letta.mobile.data.canvas.CanvasAcl
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.CanvasDocumentStore
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.CanvasStorageFaults
import com.letta.mobile.data.canvas.CanvasStorageHealth
import com.letta.mobile.data.canvas.InMemoryCanvasArchiveStore
import com.letta.mobile.data.canvas.InMemoryCanvasDocumentStore
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasLibraryControllerTest {
    @Test
    fun retryDoesNotRepeatCreationThatFailedAfterPersisting() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        var writes = 0
        val store = object : CanvasDocumentStore by backing {
            override suspend fun upsert(doc: CanvasDocument) {
                writes++
                backing.upsert(doc)
                error("Storage acknowledgement timed out")
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var navigated = false
        library.createNew(AgentId("agent")) { navigated = true }
        runCurrent()
        assertNotNull(library.state.value.error)
        assertFalse(navigated)
        library.refresh()
        runCurrent()
        assertEquals(1, writes)
        assertEquals("agent", library.state.value.documents.single().agentId)
        assertNull(library.state.value.error)
    }

    @Test
    fun failedRefreshRetainsBoardsAndArchiveThenRetryRecovers() = runTest {
        val board = CanvasDocument(id = CanvasId("retained"), title = "Keep me")
        val backing = InMemoryCanvasDocumentStore()
        backing.upsert(board)
        var fail = false
        val store = object : CanvasDocumentStore by backing {
            override suspend fun listAll(): List<CanvasDocument> {
                check(!fail) { "Storage timed out" }
                return backing.listAll()
            }
        }
        val archive = InMemoryCanvasArchiveStore()
        archive.setArchived(board.id, true)
        val library = CanvasLibraryController(store, backgroundScope, archive, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        fail = true
        library.refresh()
        runCurrent()
        assertEquals(listOf(board), library.state.value.documents)
        assertEquals(setOf(board.id), library.state.value.archived)
        assertNotNull(library.state.value.error)
        assertFalse(library.state.value.isLoading)
        var homeStillRuns = false
        backgroundScope.launch { homeStillRuns = true }
        runCurrent()
        assertTrue(homeStillRuns)
        fail = false
        library.refresh()
        runCurrent()
        assertNull(library.state.value.error)
        assertEquals(listOf(board), library.state.value.documents)
    }

    @Test
    fun retryBeforeFirstSuccessfulLoadRetainsNoticeWhileReadIsPending() = runTest {
        var failing = true
        val gate = CompletableDeferred<Unit>()
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore() {
            override suspend fun listAll(): List<CanvasDocument> {
                check(!failing) { "Storage unavailable" }
                gate.await()
                return emptyList()
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        val notice = assertNotNull(library.state.value.error)
        failing = false
        library.refresh()
        runCurrent()
        assertTrue(library.state.value.isLoading)
        assertFalse(library.state.value.hasLoaded)
        assertEquals(notice, library.state.value.error)
        gate.complete(Unit)
        runCurrent()
        assertTrue(library.state.value.hasLoaded)
        assertNull(library.state.value.error)
    }

    @Test
    fun concurrentRefreshesShareOneStorageRead() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore() {
            override suspend fun listAll(): List<CanvasDocument> {
                reads++
                gate.await()
                return emptyList()
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        repeat(5) { library.refresh() }
        runCurrent()
        assertEquals(1, reads)
        assertTrue(library.state.value.isLoading)
        gate.complete(Unit)
        runCurrent()
        assertFalse(library.state.value.isLoading)
    }

    @Test
    fun cancellationDoesNotBecomeAStorageError() = runTest {
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore() {
            override suspend fun listAll(): List<CanvasDocument> {
                throw kotlinx.coroutines.CancellationException("Window closed")
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        assertNull(library.state.value.error)
        assertFalse(library.state.value.isLoading)
    }

    @Test
    fun failedOpenDoesNotInvokeNavigationAndRetryOnlyReads() = runTest {
        var writes = 0
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore() {
            override suspend fun get(id: CanvasId): CanvasDocument? = error("Lookup timed out")
            override suspend fun upsert(doc: CanvasDocument) { writes++ }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var navigated = false
        library.open(CanvasId("unavailable")) { navigated = true }
        runCurrent()
        assertFalse(navigated)
        assertNotNull(library.state.value.error)
        library.refresh()
        runCurrent()
        assertEquals(0, writes)
        assertNull(library.state.value.error)
    }

    @Test
    fun refreshFiltersPrivateMetadataAndArchivedIdsButKeepsPublicAndLegacyBoards() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val private = board("private", readers = setOf("someone-else"))
        val accessible = board("readable", readers = setOf("owner"))
        val public = board("public", readers = emptySet())
        val legacy = CanvasDocument(CanvasId("legacy"), title = "Legacy")
        listOf(private, accessible, public, legacy).forEach { backing.upsert(it) }
        val archive = InMemoryCanvasArchiveStore()
        archive.setArchived(private.id, true)
        archive.setArchived(accessible.id, true)
        val library = CanvasLibraryController(backing, backgroundScope, archive, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        assertEquals(setOf(accessible.id, public.id, legacy.id), library.state.value.documents.map { it.id }.toSet())
        assertEquals(setOf(accessible.id), library.state.value.archived)
        assertTrue(library.state.value.hasLoaded)
    }

    @Test
    fun compatibleCallerWithoutAuthorityCannotListSelectOpenOrCreate() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val public = board("public", readers = emptySet())
        backing.upsert(public)
        var reads = 0
        var writes = 0
        val store = object : CanvasDocumentStore by backing {
            override suspend fun listAll(): List<CanvasDocument> { reads++; return backing.listAll() }
            override suspend fun get(id: CanvasId): CanvasDocument? { reads++; return backing.get(id) }
            override suspend fun upsert(doc: CanvasDocument) { writes++; backing.upsert(doc) }
        }
        val library = CanvasLibraryController(store, backgroundScope)
        var callbacks = 0
        library.refresh()
        library.select(public.id) { callbacks++ }
        library.open(public.id) { callbacks++ }
        library.createNew(null) { callbacks++ }
        runCurrent()
        assertEquals(0, callbacks)
        assertEquals(0, reads)
        assertEquals(0, writes)
        assertTrue(library.state.value.documents.isEmpty())
        assertFalse(library.state.value.hasLoaded)
        assertNotNull(library.state.value.error)
    }

    @Test
    fun selectionRechecksRevokedAccessAndMissingTargetsWithoutWriting() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val document = board("revoked", readers = setOf("owner"))
        backing.upsert(document)
        var writes = 0
        val store = object : CanvasDocumentStore by backing {
            override suspend fun upsert(doc: CanvasDocument) { writes++; backing.upsert(doc) }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.refresh()
        runCurrent()
        backing.upsert(document.copy(acl = document.acl?.copy(readerUserIds = setOf("other"))))
        var callbacks = 0
        library.select(document.id) { callbacks++ }
        library.open(document.id) { callbacks++ }
        runCurrent()
        val revokedError = library.state.value.error
        assertFalse(library.state.value.documents.any { it.id == document.id })
        library.select(CanvasId("missing")) { callbacks++ }
        runCurrent()
        assertEquals(revokedError, library.state.value.error)
        assertEquals(0, callbacks)
        assertEquals(0, writes)
    }

    @Test
    fun selectionReturnsCanvasIdentityWithoutChangingDocumentOrDefaults() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val document = board("chosen", readers = setOf("owner")).copy(conversationId = "original-conversation")
        store.upsert(document)
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var selected: CanvasId? = null
        library.select(document.id) { selected = it }
        runCurrent()
        assertEquals(document.id, selected)
        assertEquals(document, store.get(document.id))
    }

    @Test
    fun principalChangeDuringRefreshDiscardsOldAndIncomingMetadata() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        backing.upsert(board("old-reader", readers = setOf("owner")))
        var actor: String? = "user:owner"
        var gate: CompletableDeferred<Unit>? = null
        val store = object : CanvasDocumentStore by backing {
            override suspend fun listAll(): List<CanvasDocument> {
                gate?.await()
                return backing.listAll()
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { actor })
        library.refresh()
        runCurrent()
        assertEquals(1, library.state.value.documents.size)
        gate = CompletableDeferred()
        library.refresh()
        runCurrent()
        actor = "user:other"
        gate?.complete(Unit)
        runCurrent()
        assertTrue(library.state.value.documents.isEmpty())
        assertFalse(library.state.value.hasLoaded)
        assertNotNull(library.state.value.error)
        actor = null
        library.refresh()
        runCurrent()
        assertTrue(library.state.value.documents.isEmpty())
    }

    @Test
    fun pendingSelectionCannotOutliveItsReader() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val document = board("pending", readers = setOf("owner"))
        backing.upsert(document)
        val gate = CompletableDeferred<Unit>()
        var actor: String? = "user:owner"
        val store = object : CanvasDocumentStore by backing {
            override suspend fun get(id: CanvasId): CanvasDocument? {
                gate.await()
                return backing.get(id)
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { actor })
        var selected = false
        library.select(document.id) { selected = true }
        runCurrent()
        actor = null
        gate.complete(Unit)
        runCurrent()
        assertFalse(selected)
        assertTrue(library.state.value.documents.isEmpty())
        assertNotNull(library.state.value.error)
    }

    @Test
    fun openRechecksRevocationBeforeHandingSessionToHost() = runTest {
        val document = board("during-open", readers = setOf("owner"))
        val revoked = document.copy(acl = CanvasAcl("creator", readerUserIds = setOf("other")))
        var reads = 0
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore() {
            override suspend fun get(id: CanvasId): CanvasDocument {
                reads++
                return if (reads < 3) document else revoked
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var opened = false
        library.open(document.id) { opened = true }
        runCurrent()
        assertEquals(3, reads)
        assertFalse(opened)
        assertNotNull(library.state.value.error)
    }

    @Test
    fun newCanvasBelongsToTrustedHumanAndDoesNotBindAConversation() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var created: CanvasDocument? = null
        library.createNew(AgentId("assistant")) { created = it.document.value }
        runCurrent()
        val document = assertNotNull(created)
        assertEquals("user:owner", document.acl?.ownerUserId)
        assertEquals(setOf("assistant"), document.acl?.writerAgentIds)
        assertNull(document.conversationId)
        assertEquals(document, store.get(document.id))
    }

    @Test
    fun switchToAccessibleCanvasOwnedElsewhereFlushesBeforeHostCommit() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val original = board("current", setOf("owner")).copy(conversationId = "current-conversation")
        val elsewhere = board("elsewhere", setOf("owner")).copy(conversationId = "other-conversation")
        store.upsert(original)
        store.upsert(elsewhere)
        var mounted = assertNotNull(CanvasSession.open(store, original.id))
        val events = mutableListOf<String>()
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.switchTo(elsewhere.id, mounted, { events += "flush"; true }, { events += "commit" }) {
            mounted = it
        }
        runCurrent()
        assertEquals(listOf("flush", "commit"), events)
        assertEquals(elsewhere.id, mounted.canvasId)
        assertEquals("other-conversation", store.get(elsewhere.id)?.conversationId)
        assertEquals(original, store.get(original.id))
    }

    @Test
    fun failedEditorCloseAndFailedBindingCommitKeepPreviousMount() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val current = board("current", setOf("owner"))
        val target = board("target", setOf("owner"))
        store.upsert(current)
        store.upsert(target)
        val original = assertNotNull(CanvasSession.open(store, current.id))
        var mounted = original
        var commits = 0
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        library.switchTo(target.id, original, { false }, { commits++ }) { mounted = it }
        runCurrent()
        assertEquals(0, commits)
        assertEquals(original, mounted)
        assertNotNull(library.state.value.error)
        library.switchTo(target.id, original, { true }, {
            commits++
            error("Host binding persistence failed")
        }) { mounted = it }
        runCurrent()
        assertEquals(1, commits)
        assertEquals(original, mounted)
        assertNotNull(library.state.value.error)
    }

    @Test
    fun revocationWhileOldEditorFlushesPreventsBindingCommit() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val target = board("target", setOf("owner"))
        store.upsert(target)
        val gate = CompletableDeferred<Boolean>()
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var commits = 0
        library.switchTo(target.id, null, { gate.await() }, { commits++ }) { error("Revoked target mounted") }
        runCurrent()
        store.upsert(target.copy(acl = CanvasAcl("creator", readerUserIds = setOf("other"))))
        gate.complete(true)
        runCurrent()
        assertEquals(0, commits)
        assertNotNull(library.state.value.error)
    }

    @Test
    fun latestDoubleSelectionWinsBeforeAnOlderFlushCompletes() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val first = board("first", setOf("owner"))
        val second = board("second", setOf("owner"))
        store.upsert(first)
        store.upsert(second)
        val gate = CompletableDeferred<Boolean>()
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        val committed = mutableListOf<CanvasId>()
        library.switchTo(first.id, null, { gate.await() }, {}) { committed += it.canvasId }
        runCurrent()
        library.switchTo(second.id, null, { true }, {}) { committed += it.canvasId }
        runCurrent()
        gate.complete(true)
        runCurrent()
        assertEquals(listOf(second.id), committed)
    }

    @Test
    fun selectionDoesNotMountUntilHostPersistenceAcknowledges() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val target = board("target", setOf("owner"))
        store.upsert(target)
        val persisted = CompletableDeferred<Unit>()
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var mounted: CanvasId? = null
        library.switchTo(target.id, null, { true }, { persisted.await() }) { mounted = it.canvasId }
        runCurrent()
        assertNull(mounted)
        assertTrue(library.state.value.isLoading)
        persisted.complete(Unit)
        runCurrent()
        assertEquals(target.id, mounted)
    }

    @Test
    fun latestIdentitySelectionSupersedesAnOlderPendingLookup() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val first = board("first", setOf("owner"))
        val second = board("second", setOf("owner"))
        backing.upsert(first)
        backing.upsert(second)
        val gate = CompletableDeferred<Unit>()
        val store = object : CanvasDocumentStore by backing {
            override suspend fun get(id: CanvasId): CanvasDocument? {
                if (id == first.id) gate.await()
                return backing.get(id)
            }
        }
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        val selected = mutableListOf<CanvasId>()
        library.select(first.id) { selected += it }
        runCurrent()
        library.select(second.id) { selected += it }
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(second.id), selected)
    }

    @Test
    fun undurableCurrentSessionPreventsSwitchUntilItsSaveRecovers() = runTest {
        val backing = InMemoryCanvasDocumentStore()
        val faults = CanvasStorageFaults()
        var durable = true
        val store = object : CanvasDocumentStore by backing, CanvasStorageHealth {
            override val storageFaults = faults.faults
            override fun saveFailureGeneration(canvasId: CanvasId): Long = faults.saveFailureGeneration(canvasId)
            override suspend fun awaitDurableSave(canvasId: CanvasId): Boolean = durable
        }
        val current = CanvasSession.create(store)
        val target = board("target", setOf("owner"))
        store.upsert(target)
        durable = false
        current.saveScene("""{"elements":[{"id":"unsaved","type":"rect"}]}""")
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        var mounted = current
        library.switchTo(target.id, current, { true }, {}) { mounted = it }
        runCurrent()
        assertEquals(current, mounted)
        assertNotNull(library.state.value.error)
        durable = true
        library.switchTo(target.id, current, { true }, {}) { mounted = it }
        runCurrent()
        assertEquals(target.id, mounted.canvasId)
        assertTrue(assertNotNull(store.get(current.canvasId)).sceneJson.contains("unsaved"))
    }

    @Test
    fun principalChangeDuringPersistenceAcknowledgementKeepsPreviousMount() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val target = board("target", setOf("owner"))
        store.upsert(target)
        var actor: String? = "user:owner"
        val library = CanvasLibraryController(store, backgroundScope, actorId = { actor })
        val acknowledged = CompletableDeferred<Unit>()
        var mounted: CanvasId? = null
        library.switchTo(target.id, null, { true }, { acknowledged.await() }) { mounted = it.canvasId }
        runCurrent()
        actor = null
        acknowledged.complete(Unit)
        runCurrent()
        assertNull(mounted)
        assertNotNull(library.state.value.error)
    }

    @Test
    fun readRevocationDuringPersistenceAcknowledgementKeepsPreviousMount() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val target = board("target", setOf("owner"))
        store.upsert(target)
        val library = CanvasLibraryController(store, backgroundScope, actorId = { "user:owner" })
        val acknowledged = CompletableDeferred<Unit>()
        var mounted: CanvasId? = null
        library.switchTo(target.id, null, { true }, { acknowledged.await() }) { mounted = it.canvasId }
        runCurrent()
        store.upsert(target.copy(acl = CanvasAcl("creator", readerUserIds = setOf("other"))))
        acknowledged.complete(Unit)
        runCurrent()
        assertNull(mounted)
        assertNotNull(library.state.value.error)
    }

    private fun board(id: String, readers: Set<String>) = CanvasDocument(
        CanvasId(id),
        title = "Title $id",
        sceneJson = "private snippet $id",
        acl = CanvasAcl(ownerUserId = "creator", readerUserIds = readers),
    )

}
