package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlazaAnchorsTest {
    @Test
    fun friendsRememberEachOtherWithoutStaleLinks() {
        val settings = InMemorySecureSettingsStore()
        val first = SettingsPlazaAnchorStorage(settings)
        first.met("a", "b")
        val second = SettingsPlazaAnchorStorage(settings)
        assertEquals("a", second.preferredFriend("b"))
        assertEquals("b", second.preferredFriend("a"))
        second.met("b", "c")
        assertEquals(null, second.preferredFriend("a"))
        assertEquals("c", second.preferredFriend("b"))
    }

    private val tuning = CastTuning(gap = 4f, huddleGap = 4f, guardMargin = 4f, step = 2f)
    private val body = CastBody("agent", tile = 40f, bodyShare = 0.6f, activity = 1)

    @Test
    fun restoresNormalizedHomeAfterRelaunchAndResize() {
        val settings = InMemorySecureSettingsStore()
        val original = CastField(200f, 160f)
        val anchors = PlazaAnchors()
        anchors.place(body.id, body, Offset(120f, 60f), original)
        SettingsPlazaAnchorStorage(settings).save(anchors.positions())

        val restored = SettingsPlazaAnchorStorage(settings).load().getValue(body.id)
        assertEquals(Offset(120f, 60f), restored.resolve(body, original))
        assertEquals(Offset(195f, 80f), restored.resolve(body, CastField(300f, 200f)))
    }

    @Test
    fun restoredHomeSearchesAwayFromGuards() {
        val field = CastField(200f, 160f, guards = listOf(Rect(110f, 50f, 170f, 110f)))
        val anchors = mapOf(body.id to PlazaAnchor.from(body, Offset(120f, 60f), field))
        val at = ClusterCastPhysics(tuning).settle(listOf(body), field, emptyMap(), anchors).getValue(body.id)

        assertFalse(CastRules.overlaps(CastRules.bodyRect(body, at), field.guards.single()))
        assertTrue(CastRules.tileRect(body, at).right <= field.width)
        assertTrue(CastRules.tileRect(body, at).bottom <= field.height)
    }

    @Test
    fun cancelledDragKeepsTheExistingHome() {
        val field = CastField(200f, 160f)
        val anchors = mapOf(body.id to PlazaAnchor.from(body, Offset(120f, 60f), field))
        val sim = MascotCastSim(ClusterCastPhysics(tuning))
        sim.update(listOf(body), field)
        sim.updateAnchors(anchors)
        val home = sim.spots

        sim.hold(body.id, Offset(10f, 10f))
        sim.release(body.id)

        assertEquals(home, sim.spots)
    }
}
