package com.letta.mobile.data.canvas

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class CanvasSessionTest {

    @Test
    fun revisionIncrementsOnSave() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val session = CanvasSession.create(
            store = store,
            title = "Design Draft",
            initialSceneJson = """{"elements":[]}""",
        )

        assertEquals(1L, session.document.value?.revision)
        assertEquals("""{"elements":[]}""", session.sceneJsonOrEmpty())

        val savedDoc1 = session.saveScene("""{"elements":[{"id":"1"}]}""")
        assertEquals(2L, savedDoc1.revision)
        assertEquals(2L, session.document.value?.revision)
        // The stored scene carries the replace's provenance now; what DrawBox is handed is the
        // scene that was saved.
        assertEquals(
            """{"elements":[{"id":"1"}]}""",
            CanvasOpProjector.stripMetadataForDrawBox(session.sceneJsonOrEmpty()),
        )

        val savedDoc2 = session.saveScene("""{"elements":[{"id":"1"},{"id":"2"}]}""")
        assertEquals(3L, savedDoc2.revision)
        assertEquals(3L, session.document.value?.revision)
    }

    @Test
    fun emptySceneAllowedOnSave() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val session = CanvasSession.create(
            store = store,
            title = "Empty Scene Test",
            initialSceneJson = """{"elements":[{"id":"shape"}]}""",
        )

        assertEquals(1L, session.document.value?.revision)

        val clearedDoc = session.saveScene("")
        assertEquals(2L, clearedDoc.revision)
        // A cleared canvas is now an empty scene rather than an empty string. The workspace only
        // imports a scene it considers non-blank, so storing "" meant clearing left the previous
        // drawing on screen.
        assertEquals(
            """{"bgColor":"#ffffffff","elements":[]}""",
            CanvasOpProjector.stripMetadataForDrawBox(clearedDoc.sceneJson),
        )

        // Verify persisted in store
        val inStore = store.get(session.canvasId)
        assertEquals(
            """{"bgColor":"#ffffffff","elements":[]}""",
            CanvasOpProjector.stripMetadataForDrawBox(inStore?.sceneJson.orEmpty()),
        )
        assertEquals(2L, inStore?.revision)
    }

    @Test
    fun killAndReopenSameCanvasIdRestoresElements() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val canvasId = CanvasId("canvas-persistent-1")

        // Session 1: Create and write diagram elements
        val session1 = CanvasSession.create(
            store = store,
            canvasId = canvasId,
            title = "Architecture",
            initialSceneJson = """{"bgColor":-1,"elements":[{"id":"box1","type":"rect"}]}""",
        )
        session1.saveScene("""{"bgColor":-1,"elements":[{"id":"box1"},{"id":"box2"}]}""")

        // Simulate kill / reopen by creating a completely fresh CanvasSession pointing to same canvasId
        val session2 = CanvasSession(canvasId = canvasId, store = store)
        val loaded = session2.load()

        assertNotNull(loaded)
        assertEquals(canvasId, loaded.id)
        assertEquals(2L, loaded.revision)
        assertEquals(
            """{"bgColor":-1,"elements":[{"id":"box1"},{"id":"box2"}]}""",
            CanvasOpProjector.stripMetadataForDrawBox(loaded.sceneJson),
        )
        assertEquals(
            """{"bgColor":-1,"elements":[{"id":"box1"},{"id":"box2"}]}""",
            CanvasOpProjector.stripMetadataForDrawBox(session2.sceneJsonOrEmpty()),
        )
        assertEquals("Architecture", loaded.title)
    }

    @Test
    fun getOrCreateForConversationReusesExistingDocument() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val convId = "conversation-alpha"

        val sessionA = CanvasSession.getOrCreateForConversation(
            store = store,
            conversationId = convId,
            agentId = "agent-x",
            title = "Conv Canvas",
        )
        val initialId = sessionA.canvasId
        sessionA.saveScene("""{"elements":[{"id":"note"}]}""")

        // Call getOrCreate again for same conversation
        val sessionB = CanvasSession.getOrCreateForConversation(
            store = store,
            conversationId = convId,
        )

        assertEquals(initialId, sessionB.canvasId)
        assertEquals(
            """{"elements":[{"id":"note"}]}""",
            CanvasOpProjector.stripMetadataForDrawBox(sessionB.sceneJsonOrEmpty()),
        )
        assertEquals(2L, sessionB.document.value?.revision)
    }
}
