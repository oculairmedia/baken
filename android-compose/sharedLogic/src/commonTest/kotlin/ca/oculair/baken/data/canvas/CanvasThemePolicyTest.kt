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
