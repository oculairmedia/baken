package ca.oculair.baken.data.canvas

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasThemePolicyTest {
    private fun stroke(id: String) = CanvasOp.AddElementOp(id, CanvasSession.LOCAL_USER_ACTOR_ID, 1L, id, """{"id":"$id"}""")

    @Test
    fun replayOnlyFollowsARecordedPolicy() {
        val policy = Json.decodeFromString<CanvasOp>(CanvasThemeFixture.POLICY)
        val marked = CanvasOpProjector.project("", listOf(policy))
        assertTrue("_followTheme" in marked)
        val legacy = CanvasOpProjector.stripMetadataForDrawBox(Json.parseToJsonElement(marked).jsonObject)
        assertEquals(Json.parseToJsonElement(CanvasThemeFixture.LEGACY).jsonObject, legacy)
        val white = CanvasOp.SetBackgroundOp("white", "a", 2L, "#ffffffff")
        assertFalse("_followTheme" in CanvasOpProjector.project(marked, listOf(white)))
        for (saved in listOf("", CanvasThemeFixture.LEGACY, CanvasThemeFixture.OMITTED)) {
            assertFalse("_followTheme" in CanvasOpProjector.project(saved, listOf(stroke("old"))))
        }
    }

    @Test
    fun replacementDistinguishesOmissionFromWhite() {
        val current = CanvasThemeFixture.MARKED
        val white = CanvasThemeFixture.LEGACY
        assertTrue("_followTheme" in replacementPolicy(current, CanvasThemeFixture.OMITTED, white))
        assertFalse("_followTheme" in replacementPolicy(current, white, white))
        assertFalse("_followTheme" in replacementPolicy(white, CanvasThemeFixture.OMITTED, white))
    }

    @Test
    fun offlineFirstStrokeSurvivesReopen() = runTest {
        val store = InMemoryCanvasDocumentStore()
        val board = CanvasSession.create(store)
        val op = CanvasThemeFixture.first
        board.applyLocal(op)
        val doc = checkNotNull(store.get(board.canvasId))
        assertEquals(op.opId, doc.themeCreation)
        assertEquals(op, board.opLog.getOps(board.canvasId, 0).single())
        assertTrue("_followTheme" in checkNotNull(CanvasSession.open(store, board.canvasId)).sceneJsonOrEmpty())
    }

    @Test
    fun oldHostIgnoresEarlyStrokeIntent() = runTest {
        val store = InMemoryCanvasRelayStore()
        val topic = CanvasThemeFixture.TOPIC
        store.append(topic, stroke("history"), "legacy")
        val writer = CanvasRelayHost(store, { "host" }).connect("pending") { }
        writer.receive(CanvasRelayMessage.Join(topic, "new"))
        writer.receive(CanvasRelayMessage.Publish(topic, CanvasThemeFixture.first, true))
        assertFalse(store.readAfter(topic, 0).any { it.followTheme })
    }

    @Test
    fun simultaneousFirstStrokesConvergeOnReplay() = runTest {
        val store = InMemoryCanvasRelayStore()
        val host = CanvasRelayHost(store, { "host" })
        val topic = CanvasThemeFixture.TOPIC
        val writers = listOf("a", "b").map { host.connect(it) { } }
        writers.forEach { it.receive(CanvasRelayMessage.Join(topic, "new")) }
        writers.forEachIndexed { index, writer -> writer.receive(CanvasRelayMessage.Publish(topic, stroke("s$index"), true)) }
        val entries = store.readAfter(topic, 0)
        assertEquals(listOf(true, false), entries.map { it.followTheme })
        val white = CanvasOp.SetBackgroundOp("manual", "a", 1L, "#ffffffff")
        val marked = entries.projectRelayScene()
        assertTrue("_followTheme" in marked)
        assertFalse("_followTheme" in CanvasOpProjector.project(marked, listOf(white)))
        assertFalse("_followTheme" in (entries + CanvasRelayEntry(3, white, "a")).projectRelayScene())
    }
}
