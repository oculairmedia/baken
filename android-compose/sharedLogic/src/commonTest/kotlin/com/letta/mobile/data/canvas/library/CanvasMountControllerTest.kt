@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.letta.mobile.data.canvas.library

import com.letta.mobile.data.canvas.CanvasAcl
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.InMemoryCanvasDocumentStore
import com.letta.mobile.data.canvas.NotebookDocumentId
import com.letta.mobile.data.canvas.notes.NoteTestBackend
import com.letta.mobile.data.canvas.notes.NotebookNoteSession
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CanvasMountControllerTest {
    @Test
    fun concurrentBindIfAbsentMountsTheAuthoritativeWinnerInBothClients() = runTest {
        val f = Fixture(backgroundScope)
        val first = f.board("first")
        val winner = f.board("winner")
        val releaseFirst = CompletableDeferred<Unit>()
        f.authority.default = first.id
        f.authority.beforeBind = { if (it == first.id) releaseFirst.await() }
        val a = f.mount("conversation")
        val b = f.mount("conversation")
        var mountedA: CanvasSession? = null
        var mountedB: CanvasSession? = null
        a.resolve { mountedA = it }
        runCurrent()
        assertNull(mountedA)
        f.authority.default = winner.id
        b.resolve { mountedB = it }
        runCurrent()
        assertEquals(winner.id, mountedB?.canvasId)
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(winner.id, mountedA?.canvasId)
        assertEquals(listOf(first.id, winner.id), f.authority.proposals)
        assertEquals(winner.id, f.authority.bindings[a.conversationId])
        assertEquals(first, f.store.get(first.id))
    }

    @Test
    fun twoConversationsShareDefaultThenOverrideIndependentlyWithoutChangingProvenance() = runTest {
        val f = Fixture(backgroundScope)
        val shared = f.board("shared")
        val override = f.board("override")
        f.authority.default = shared.id
        val a = f.mount("a")
        val b = f.mount("b")
        var mountedA: CanvasSession? = null
        var mountedB: CanvasSession? = null
        a.resolve { mountedA = it }
        b.resolve { mountedB = it }
        runCurrent()
        assertEquals(shared.id, mountedA?.canvasId)
        assertEquals(shared.id, mountedB?.canvasId)
        a.switchTo(override.id, assertNotNull(mountedA), { true }) { mountedA = it }
        runCurrent()
        assertEquals(override.id, mountedA.canvasId)
        assertEquals(shared.id, mountedB?.canvasId)
        assertEquals(mapOf(a.conversationId to override.id, b.conversationId to shared.id), f.authority.bindings)
        assertEquals(shared.id, f.authority.default)
        assertEquals(shared, f.store.get(shared.id))
        assertEquals(override, f.store.get(override.id))
    }

    @Test
    fun settingDefaultDoesNotRebindOrRemountAndHasExactlyItsOwnCallback() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val next = f.board("next")
        f.authority.default = old.id
        var closes = 0
        val mount = f.mount("bound") { closes++; true }
        var mounted: CanvasSession? = null
        var mountCallbacks = 0
        var defaultCallbacks = 0
        mount.resolve { mounted = it; mountCallbacks++ }
        runCurrent()
        val original = mounted
        val ack = CompletableDeferred<Unit>()
        f.authority.beforeDefault = { ack.await() }
        mount.setAgentDefault(next.id) { defaultCallbacks++ }
        runCurrent()
        assertEquals(0, defaultCallbacks)
        assertSame(original, mounted)
        assertEquals(old.id, f.authority.default)
        ack.complete(Unit)
        runCurrent()
        assertEquals(1, defaultCallbacks)
        assertEquals(1, mountCallbacks)
        assertEquals(0, closes)
        assertSame(original, mounted)
        assertEquals(old.id, f.authority.bindings[mount.conversationId])
        assertEquals(next.id, f.authority.default)
        assertEquals(0, f.authority.replacements)
        var newMount: CanvasSession? = null
        f.mount("new").resolve { newMount = it }
        runCurrent()
        assertEquals(next.id, newMount?.canvasId)
    }

    @Test
    fun reopenedBindingPrecedesChangedDefaultWithoutAnotherBind() = runTest {
        val f = Fixture(backgroundScope)
        val bound = f.board("bound")
        val newerDefault = f.board("new-default")
        val conversation = ConversationId("reopened")
        f.authority.bindings[conversation] = bound.id
        f.authority.default = newerDefault.id
        var mounted: CanvasSession? = null
        f.mount(conversation.value).resolve { mounted = it }
        runCurrent()
        assertEquals(bound.id, mounted?.canvasId)
        assertEquals(0, f.authority.defaultReads)
        assertTrue(f.authority.proposals.isEmpty())
    }

    @Test
    fun unauthorizedAtomicWinnerRetainsOldMountAndDoesNotFallBackToProposal() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val proposed = f.board("proposed")
        val denied = f.board("denied", "someone-else")
        val mount = f.mount("race")
        val original = assertNotNull(CanvasSession.open(f.store, old.id))
        var mounted = original
        f.authority.default = proposed.id
        f.authority.beforeBind = { f.authority.bindings[mount.conversationId] = denied.id }
        mount.resolve { mounted = it }
        runCurrent()
        assertSame(original, mounted)
        assertNotNull(mount.library.state.value.error)
        assertEquals(denied.id, f.authority.bindings[mount.conversationId])
        assertEquals(listOf(proposed.id), f.authority.proposals)
        assertEquals(3, f.store.listAll().size)
    }

    @Test
    fun failedDurableBindingAcknowledgementRetainsMountAndNeverReportsSelectionSuccess() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val target = f.board("target")
        val mount = f.mount("bound")
        f.authority.bindings[mount.conversationId] = old.id
        val original = assertNotNull(CanvasSession.open(f.store, old.id))
        var mounted = original
        val ack = CompletableDeferred<Unit>()
        f.authority.beforeReplace = { ack.await(); error("durable write failed") }
        mount.switchTo(target.id, original, { true }) { mounted = it }
        runCurrent()
        assertSame(original, mounted)
        ack.complete(Unit)
        runCurrent()
        assertSame(original, mounted)
        assertEquals(old.id, f.authority.bindings[mount.conversationId])
        assertNotNull(mount.library.state.value.error)
        assertEquals(0, f.authority.replacements)
    }

    @Test
    fun failedInitialBindAcknowledgementRetainsMountAndNeverFallsBack() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val target = f.board("target")
        val mount = f.mount("unbound")
        f.authority.default = target.id
        f.authority.beforeBind = { error("host persistence failed") }
        val original = assertNotNull(CanvasSession.open(f.store, old.id))
        var mounted = original
        mount.resolve { mounted = it }
        runCurrent()
        assertSame(original, mounted)
        assertNull(f.authority.bindings[mount.conversationId])
        assertEquals(2, f.store.listAll().size)
        assertNotNull(mount.library.state.value.error)
    }

    @Test
    fun failedDefaultAcknowledgementDoesNotReportSuccessOrChangeBinding() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val target = f.board("target")
        val mount = f.mount("bound")
        f.authority.bindings[mount.conversationId] = old.id
        f.authority.default = old.id
        f.authority.beforeDefault = { error("default persistence denied") }
        var callbacks = 0
        mount.setAgentDefault(target.id) { callbacks++ }
        runCurrent()
        assertEquals(0, callbacks)
        assertEquals(old.id, f.authority.default)
        assertEquals(old.id, f.authority.bindings[mount.conversationId])
        assertEquals(0, f.authority.replacements)
        assertNotNull(mount.library.state.value.error)
    }

    @Test
    fun newerSelectionDuringOldAcknowledgementPreventsOldMountCallback() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val first = f.board("first")
        val last = f.board("last")
        val mount = f.mount("bound")
        val original = assertNotNull(CanvasSession.open(f.store, old.id))
        val callbacks = mutableListOf<CanvasId>()
        val ack = CompletableDeferred<Unit>()
        f.authority.beforeReplace = { ack.await() }
        mount.switchTo(first.id, original, { true }) { callbacks += it.canvasId }
        runCurrent()
        mount.switchTo(last.id, original, { true }) { callbacks += it.canvasId }
        ack.complete(Unit)
        runCurrent()
        assertEquals(listOf(last.id), callbacks)
        assertEquals(last.id, f.authority.bindings[mount.conversationId])
    }

    @Test
    fun deniedExistingBindingAndFailedAuthorityReadNeverTryDefaultOrCreation() = runTest {
        val f = Fixture(backgroundScope)
        val denied = f.board("denied", "someone-else")
        val accessible = f.board("default")
        val mount = f.mount("conversation")
        f.authority.bindings[mount.conversationId] = denied.id
        f.authority.default = accessible.id
        var callbacks = 0
        mount.resolve { callbacks++ }
        runCurrent()
        f.authority.failRead = true
        mount.resolve { callbacks++ }
        runCurrent()
        assertEquals(0, callbacks)
        assertEquals(0, f.authority.defaultReads)
        assertTrue(f.authority.proposals.isEmpty())
        assertEquals(2, f.store.listAll().size)
    }

    @Test
    fun noDefaultUsesAtomicConversationCreationWithHumanOwnershipThenBindsBeforeMount() = runTest {
        val f = Fixture(backgroundScope)
        val mount = f.mount("new")
        var mounted: CanvasSession? = null
        val ack = CompletableDeferred<Unit>()
        f.authority.beforeBind = { ack.await() }
        mount.resolve { mounted = it }
        runCurrent()
        assertNull(mounted)
        assertNull(f.authority.bindings[mount.conversationId])
        ack.complete(Unit)
        runCurrent()
        val document = assertNotNull(mounted?.document?.value)
        assertEquals(CanvasId.forConversation(mount.conversationId), document.id)
        assertEquals("new", document.conversationId)
        assertEquals("user:owner", document.acl?.ownerUserId)
        assertEquals(document.id, f.authority.bindings[mount.conversationId])
        assertNull(f.authority.default)
    }

    @Test
    fun injectedExistingNoteCloseBarrierBlocksSwitchUntilItsHistoryIsDurable() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.board("old")
        val target = f.board("target")
        val noteBackend = NoteTestBackend(NotebookDocumentId("00112233445566778899aabbccddeeff"))
        val note = NotebookNoteSession(noteBackend.source.id, noteBackend)
        note.refresh()
        note.edit("keep my draft")
        noteBackend.persist = false
        val mount = f.mount("conversation", note::prepareClose)
        val original = assertNotNull(CanvasSession.open(f.store, old.id))
        var mounted = original
        var drawingFlushes = 0
        mount.switchTo(target.id, original, { drawingFlushes++; true }) { mounted = it }
        runCurrent()
        assertSame(original, mounted)
        assertTrue(note.state.value.pendingDurability)
        assertEquals(0, drawingFlushes)
        assertEquals(0, f.authority.replacements)
        noteBackend.persist = true
        mount.switchTo(target.id, original, { drawingFlushes++; true }) { mounted = it }
        runCurrent()
        assertEquals(target.id, mounted.canvasId)
        assertFalse(note.state.value.dirty)
        assertEquals(1, noteBackend.saves, "the injected lifecycle retries history without saving twice")
        assertEquals(1, noteBackend.flushes)
        assertEquals(1, drawingFlushes)
        assertEquals(1, f.authority.replacements)
    }

    private class Fixture(private val scope: CoroutineScope) {
        val store = InMemoryCanvasDocumentStore()
        val authority = TestAuthority()

        suspend fun board(id: String, reader: String = "owner"): CanvasDocument = CanvasDocument(
            CanvasId(id),
            title = id,
            conversationId = "provenance-$id",
            acl = CanvasAcl(ownerUserId = "creator", readerUserIds = setOf(reader)),
        ).also { store.upsert(it) }

        fun mount(conversation: String, beforeSwitch: suspend () -> Boolean = { true }) = CanvasMountController(
            CanvasLibraryController(store, scope, actorId = { "user:owner" }),
            authority,
            ConversationId(conversation),
            AgentId("agent"),
            beforeSwitch,
        )
    }

    // Test host only. Production must inject the approved durable service, never this map.
    private class TestAuthority : CanvasMountAuthority {
        val bindings = mutableMapOf<ConversationId, CanvasId>()
        var default: CanvasId? = null
        var defaultReads = 0
        val proposals = mutableListOf<CanvasId>()
        var replacements = 0
        var failRead = false
        var beforeBind: suspend (CanvasId) -> Unit = {}
        var beforeReplace: suspend () -> Unit = {}
        var beforeDefault: suspend () -> Unit = {}
        private val transaction = Mutex()

        override suspend fun readBinding(conversationId: ConversationId): CanvasId? {
            check(!failRead) { "Authority read denied" }
            return bindings[conversationId]
        }

        override suspend fun readDefault(agentId: AgentId): CanvasId? {
            defaultReads++
            return default
        }

        override suspend fun bindIfAbsent(conversationId: ConversationId, proposed: CanvasId): CanvasId {
            proposals += proposed
            beforeBind(proposed)
            return transaction.withLock { bindings.getOrPut(conversationId) { proposed } }
        }

        override suspend fun replaceBinding(conversationId: ConversationId, canvasId: CanvasId) {
            beforeReplace()
            transaction.withLock { bindings[conversationId] = canvasId; replacements++ }
        }

        override suspend fun setDefault(agentId: AgentId, canvasId: CanvasId) {
            beforeDefault()
            transaction.withLock { default = canvasId }
        }
    }
}
