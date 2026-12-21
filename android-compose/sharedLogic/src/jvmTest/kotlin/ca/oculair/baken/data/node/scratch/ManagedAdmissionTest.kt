package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CorePlacementGate
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.cron.CronFenceResponder
import ca.oculair.baken.data.node.core.cron.CronFenceToken
import ca.oculair.baken.data.node.core.cron.CronOccurrenceId
import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.node.core.cron.CronSession
import ca.oculair.baken.data.node.embedded.EmbeddedTurnBindings
import ca.oculair.baken.data.node.placement.InputAdmission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject

class ManagedAdmissionTest {
    private val scheduler = runtimeV2.getValue("scheduler").jsonObject
    private val current = scheduler.text("current")
    private val stale = scheduler.text("stale")
    private val token = CronFenceToken.random()
    private val cron = CronPlacementFence()
    private val responder = CronFenceResponder(cron, token)
    private var status: PlacementStatus? = null
    private var afterRead = {}
    private val writer = object : CoreNodeHandle by unusedCore() {
        override val isRunning = true
        override suspend fun placement(agent: AgentId) = status.also { afterRead() }
    }
    private var node: CoreNodeHandle? = writer
    private val gate = CorePlacementGate { node }.also {
        it.runningNode = { node }
        it.turnRegistry = TurnLedgerRegistry()
        cron.gate = it
    }
    private val remote = EmbeddedTurnBindings(gate)

    private fun manage() {
        gate.manage(TurnLedgerRegistry()) { node }
        cron.pin(CronSession(current))
    }

    @Test
    fun defaultV1StillAllowsAnUnplacedAgentAndSchedulerReplacement() = runTest {
        assertEquals(InputAdmission.Admit, gate.admission(scratchAgent))
        assertEquals(InputAdmission.Admit, remote.admission(scratchAgent))
        assertEquals("admit", ask(current, "admit"))
        assertEquals("ok", ask(stale, "settle"))
        assertEquals(emptySet(), cron.inFlight(scratchAgent))
    }

    @Test
    fun managedNoLogClosesEveryStart() = runTest {
        manage()
        assertEquals(InputAdmission.Unavailable, gate.admission(scratchAgent))
        assertEquals(InputAdmission.Unavailable, remote.admission(scratchAgent))
        assertEquals("skip", ask(current, "start"))
    }

    @Test
    fun coreLostDuringAnActiveReadCannotReleaseInput() = runTest {
        manage()
        active()
        afterRead = { node = null }
        assertEquals(InputAdmission.Unavailable, gate.admission(scratchAgent))
        assertEquals(InputAdmission.Unavailable, remote.admission(scratchAgent))
        assertEquals("skip", ask(current, "start"))
    }

    @Test
    fun retiredChildCannotAdoptOrSettleTheLiveOccurrence() = runTest {
        manage()
        active()
        assertEquals("admit", ask(current, "admit"))
        assertEquals("denied", ask(stale, "settle"))
        assertEquals("skip", ask(stale, "admit"))
        assertEquals("skip", ask(stale, "start"))
        assertEquals(setOf(CronOccurrenceId("task@0")), cron.inFlight(scratchAgent))
        assertEquals("admit", ask(current, "start"))
        assertEquals("ok", ask(current, "settle"))
        assertEquals(emptySet(), cron.inFlight(scratchAgent))
    }

    private fun active() {
        val holder = "01".repeat(32)
        status = PlacementStatus(scratchAgent.value, holder, 1u, holder, "active", null, "active", 1u)
    }

    private suspend fun ask(session: String, action: String): String {
        val line = """{"op":"cron_fence_v1","token":"${token.value}","session":"$session","action":"$action",""" +
            """"agent_id":"${scratchAgent.value}","occurrence_ids":["task@0"]}"""
        return responder.reply(line).text("decision")
    }
}
