package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.transport.appserver.observation.HostActivity
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostActivityTest {
    private val activity = HostActivity()
    private var seq = 0

    private fun receive(kind: String, fields: String, generation: Long = 0) {
        val runtime = """{"agent_id":"a","conversation_id":"c"}"""
        val raw = """{"type":"$kind","runtime":$runtime,"event_seq":${++seq},"emitted_at":"now","idempotency_key":"$seq",$fields}"""
        activity.observe(AppServerProtocol.decodeFrame(raw).copy(connectionGeneration = generation))
    }

    @Test
    fun lostStreamIsNotNeverObserved() {
        assertFalse(activity.busy("a"))
        receive("update_loop_status", """"loop_status":{"status":"PROCESSING_API_RESPONSE","turn_id":"T"}""")
        assertTrue(activity.busy("a"))
        receive("turn_finished", """"stop_reason":"end_turn","turn_id":"T"""" )
        assertFalse(activity.busy("a"))
        activity.reset(1)
        receive("update_loop_status", """"loop_status":{"status":"IDLE"}""")
        assertTrue(activity.busy("a"))
        assertFalse(activity.busy("b"))
        receive("update_loop_status", """"loop_status":{"status":"IDLE"}""", 1)
        assertFalse(activity.busy("a"))
    }

    @Test
    fun independentProcessAndSubagentSnapshots() {
        receive("update_device_status", """"device_status":{"background_processes":[{"id":"p"}]}""")
        assertTrue(activity.busy("a"))
        receive("update_subagent_state", """"subagents":[{"status":"running"}]""")
        receive("update_device_status", """"device_status":{"background_processes":[]}""")
        assertTrue(activity.busy("a"))
        receive("update_subagent_state", """"subagents":[]""")
        assertFalse(activity.busy("a"))
    }
}
