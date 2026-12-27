package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.model.CanvasId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasThemeReviewTest {
    private val replace = CanvasOp.ReplaceSceneOp("r", "user", 1L, CanvasThemeFixture.OMITTED)

    private fun follows(vararg ops: CanvasOp): Boolean {
        val checked = CanvasBatchValidator.check(CanvasThemeFixture.MARKED, ops.toList()) as CanvasBatchCheck.Valid
        return checkNotNull(CanvasOpProjector.parseSceneOrNull(checked.sceneJson)).followsCanvasTheme()
    }

    @Test fun nestedReplacement() {
        assertTrue(follows(CanvasOp.BatchOp("batch", "user", 1L, listOf(replace))))
    }

    @Test fun precedingWhiteWins() {
        assertEquals(false, follows(CanvasOp.SetBackgroundOp("w", "user", 1L, "#ffffffff"), replace))
    }

    @Test fun journalBeforeDocument() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val log = InMemoryCanvasOpLog()
        val board = CanvasSession.create(store, CanvasCreateOptions(opLog = log))
        log.append(board.canvasId, CanvasThemeFixture.first)
        assertEquals(CanvasThemeFixture.first.opId, StoreCanvasClosedBoardApplier(store, log).pendingCreation(board.canvasId))
    }

    @Test fun recoverFirstStroke() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val log = InMemoryCanvasOpLog()
        val board = CanvasSession.create(store, CanvasCreateOptions(opLog = log))
        log.append(board.canvasId, CanvasThemeFixture.first)
        val reopened = checkNotNull(CanvasSession.open(store, board.canvasId, CanvasConversationOptions(opLog = log)))
        assertEquals(CanvasThemeFixture.first.opId, reopened.document.value?.themeCreation)
        assertTrue("_followTheme" in reopened.sceneJsonOrEmpty())
    }

    @Test fun duplicateDecisionNeedsDurability() = runTest {
        val store = object : CanvasDocumentStore by InMemoryCanvasDocumentStore(), CanvasStorageHealth {
            override val storageFaults = kotlinx.coroutines.flow.MutableStateFlow(emptyList<CanvasStorageFault>())
            override fun saveFailureGeneration(canvasId: CanvasId) = 0L
            var durable = true
            override suspend fun awaitDurableSave(canvasId: CanvasId) = durable
        }
        val board = CanvasSession.create(store)
        board.applyLocal(CanvasThemeFixture.first)
        store.durable = false
        assertTrue(runCatching { board.applyRelay(CanvasThemeFixture.first, null, false) }.isFailure)
        store.durable = true
        board.applyRelay(CanvasThemeFixture.first, null, false)
        assertEquals(null, store.get(board.canvasId)?.themeCreation)
    }
}
