package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.controller.node.iroh.ended
import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycle
import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.controller.node.iroh.running
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HolderLifecycleTest {
    private val key = AppServerRuntimeScope("a", "default")
    private val turn = HolderLifecycleTurn("holder-turn", "phone-message")

    @Test
    fun keepsPhoneIdentityInRunningAndFailedTerminal() {
        val status = turn.running().getValue("loop_status").jsonObject
        assertEquals(turn.id, status.getValue("turn_id").jsonPrimitive.content)
        val end = turn.ended(key, observed = false)
        assertEquals(turn.id, end.getValue("run_id").jsonPrimitive.content)
        assertEquals(listOf(turn.client), end.getValue("client_message_ids").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("error", end.getValue("stop_reason").jsonPrimitive.content)
    }

    @Test
    fun suppressesDuplicateAcceptanceAfterClose() {
        val lifecycle = HolderLifecycle<AppServerRuntimeScope>()
        assertTrue(lifecycle.start(key, turn))
        assertFalse(lifecycle.start(key, turn))
        lifecycle.finish(key)
        assertNull(lifecycle.active(key))
        assertFalse(lifecycle.start(key, turn))
        assertTrue(lifecycle.remove(key))
        assertTrue(lifecycle.start(key, turn))
    }
}
