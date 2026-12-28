package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.transport.appserver.observation.HostActivity
import kotlin.test.Test
import kotlin.test.assertEquals

class HostTerminalStatusTest {
    @Test
    fun canonicalTerminalStatusesReleaseTheFence(): Unit {
        val activity = HostActivity()
        val rows = listOf("\"success\"" to false, "\"error\"" to false, "\"cancelled\"" to false, "null" to true, "\"future\"" to true)
        rows.forEachIndexed { seq, (status, busy) ->
            val raw = """{"type":"update_subagent_state","runtime":{"agent_id":"a","conversation_id":"c"},
                "event_seq":${seq + 1},"emitted_at":"now","idempotency_key":"$seq","subagents":[{"status":$status}]}"""
            activity.observe(AppServerProtocol.decodeFrame(raw))
            assertEquals(busy, activity.busy("a"), status)
        }
    }
}
