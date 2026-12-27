package ca.oculair.baken.data.canvas

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasThemePolicyTest {
    private fun stroke(id: String) = CanvasOp.AddElementOp(id, id, 1L, id, """{"id":"$id"}""")

    @Test
    fun replayOnlyFollowsARecordedPolicy() {
        val policy = Json.decodeFromString<CanvasOp>(CanvasThemeFixture.POLICY)
        val marked = CanvasOpProjector.project("", listOf(policy))
        assertTrue("_followTheme" in marked)
        assertEquals(Json.parseToJsonElement(CanvasThemeFixture.LEGACY), CanvasOpProjector.stripMetadataForDrawBox(Json.parseToJsonElement(marked).jsonObject))
        val white = CanvasOp.SetBackgroundOp("white", "a", 2L, "#ffffffff")
        assertFalse("_followTheme" in CanvasOpProjector.project(marked, listOf(white)))
        for (legacy in listOf("", CanvasThemeFixture.LEGACY, CanvasThemeFixture.OMITTED)) {
            assertFalse("_followTheme" in CanvasOpProjector.project(legacy, listOf(stroke("old"))))
        }
    }

    @Test
    fun simultaneousFirstStrokesConvergeOnReplay() = runTest {
        suspend fun first(id: String): CanvasOp {
            val session = CanvasSession.create(InMemoryCanvasDocumentStore())
            session.applyLocal(stroke(id))
            return session.opLog.getOps(session.canvasId, 0L).single()
        }
        val writes = listOf(first("a"), first("b"))
        val scene = CanvasOpProjector.project("", writes)
        assertEquals(scene, CanvasOpProjector.project("", writes.reversed()))
        assertTrue("_followTheme" in scene)
    }
}
