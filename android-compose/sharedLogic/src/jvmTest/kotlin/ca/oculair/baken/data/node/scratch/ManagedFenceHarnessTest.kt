package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CorePlacementGate
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.cron.CronFenceAnswer
import ca.oculair.baken.data.node.core.cron.CronOccurrenceId
import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.node.core.cron.CronSession
import ca.oculair.baken.data.node.embedded.EmbeddedTurnBindings
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.placement.dispatchCheck
import ca.oculair.baken.data.node.placement.refusalFields
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal val scratchAgent = AgentId("agent-scratch-move")
internal val runtimeV2: JsonObject by lazy {
    val fixture = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/node/runtime-host-v2.json") }.first(File::isFile)
    Json.parseToJsonElement(fixture.readText()).jsonObject.also { check(it.text("version") == "2") }
}

internal fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

internal fun unusedCore(): CoreNodeHandle = Proxy.newProxyInstance(
    CoreNodeHandle::class.java.classLoader, arrayOf(CoreNodeHandle::class.java),
) { _, method, _ -> error("Unexpected core call: ${method.name}") } as CoreNodeHandle

/** Test-only process seam. Native lifecycle, child readiness and session invalidation are injected. */
private class WriterProbe(private val fault: String) : CoreNodeHandle by unusedCore() {
    private var running: CoreNodeHandle? = this.takeUnless { fault == "missing_core" }
    override val isRunning get() = running === this
    private val network = CorePlacementGate { running }.also {
        it.runningNode = { running }
        it.turnRegistry = TurnLedgerRegistry()
    }

    private val turns = EmbeddedTurnBindings(network)

    // Stand in for the launcher withdrawing the binding. No local placement election in this model.
    fun binding(): AgentPlacementGate = when (fault) {
        "legacy_off" -> EmbeddedTurnBindings(AgentPlacementGate.Open)
        "missing_fence", "dead_fence", "old_peer", "managed_off" -> unavailable
        // The managed model has a different no-log rule from v1. Use the result of the same
        // placement read, not a second check that could race a handoff.
        else -> AgentPlacementGate { agent ->
            val result = turns.admission(agent)
            if (result == InputAdmission.Admit && !hasPlacement) InputAdmission.Unavailable else result
        }
    }

    fun unprotected() = turns

    private val unavailable = AgentPlacementGate { InputAdmission.Unavailable }

    private var hasPlacement = false

    override suspend fun placement(agent: AgentId): PlacementStatus? {
        check(agent == scratchAgent)
        hasPlacement = fault != "missing_log"
        if (!hasPlacement) return null
        if (fault == "stale_session") turns.gate = unavailable
        if (fault == "replaced_core") running = unusedCore()
        if (fault == "crash_during_move") running = null
        val state = if (fault == "moving") "moving" else "active"
        val gate = if (fault == "not_holder") "not_holder" else state
        val holder = if (fault == "not_holder") "02".repeat(32) else "01".repeat(32)
        return PlacementStatus(agent.value, holder, 1u, holder, state, null, gate, 1u)
    }
}

/** Contract harness, not a claim about a launched child or persisted restart recovery. */
class ManagedFenceHarnessTest {
    private val rows = runtimeV2.getValue("admission").jsonArray.map { it.jsonObject }

    @Test
    fun unmodifiedV1FailsManagedNoLogCase() = runTest {
        val probe = WriterProbe("missing_log")
        val admission = probe.unprotected().admission(scratchAgent)
        assertEquals(InputAdmission.Admit, admission)
        val missing = rows.single { it.text("fault") == "missing_log" }
        assertEquals("unavailable", missing.text("decision"))
        assertFailsWith<IllegalStateException> { checkStart(missing, admission == InputAdmission.Admit) }
    }

    @Test
    fun checksAllStartPaths() = runTest {
        val faults = rows.map { it.text("fault") }
        assertEquals(faults.size, faults.distinct().size, "each scenario must have exactly one decision")
        assertEquals(
            setOf(
                "active", "moving", "not_holder", "missing_core", "missing_log", "stale_session", "replaced_core",
                "crash_during_move", "missing_fence", "dead_fence", "old_peer", "managed_off", "legacy_off",
            ),
            faults.toSet(),
        )
        for (row in rows) {
            val fault = row.text("fault")
            fun fresh() = WriterProbe(fault).binding()
            val local = fresh().admission(scratchAgent)
            checkStart(row, local == InputAdmission.Admit)
            val fields = fresh().admission(scratchAgent).refusalFields()
            val dispatch = checkNotNull(fresh().dispatchCheck())(scratchAgent)
            checkStart(row, fields == null)
            checkStart(row, dispatch == null)
            checkRefusal(row, fields, dispatch)
            checkCron(row, fresh(), queued = false)
            checkCron(row, fresh(), queued = true)
        }
    }

    private fun checkRefusal(row: JsonObject, fields: JsonObject?, dispatch: String?) {
        val fault = row.text("fault")
        val expected = row.text("decision")
        // RH-3 dispatch carries only the holder hint. The input response also distinguishes moving by state.
        val error = when (expected) {
            "admit" -> return
            "unavailable" -> AgentPlacementGate.UNAVAILABLE
            "moving" -> "not_holder: agent lives on ${"01".repeat(32)}"
            "not_holder" -> "not_holder: agent lives on ${"02".repeat(32)}"
            else -> error("Unknown fixture decision: $expected")
        }
        assertEquals(error, checkNotNull(fields).text("error"), fault)
        assertEquals(error, dispatch, fault)
        val state = when (expected) {
            "moving" -> "moving"
            "not_holder" -> "active"
            else -> null
        }
        assertEquals(state, fields["placement"]?.jsonObject?.text("state"), fault)
    }

    private fun checkStart(row: JsonObject, admitted: Boolean) {
        val fault = row.text("fault")
        val expected = row.text("decision")
        if (admitted && expected != "admit") error("old writer ran: $fault")
        assertEquals(expected == "admit", admitted, fault)
    }

    private suspend fun checkCron(row: JsonObject, binding: AgentPlacementGate, queued: Boolean) {
        val cron = CronPlacementFence()
        val session = CronSession("child")
        val ids = listOf(CronOccurrenceId("probe@0"))
        if (queued) {
            cron.gate = AgentPlacementGate.Open
            assertEquals(CronFenceAnswer.Admit, cron.ask(session, scratchAgent, ids))
        }
        cron.gate = binding
        val answer = cron.ask(session, scratchAgent, ids)
        checkStart(row, answer == CronFenceAnswer.Admit)
        if (answer is CronFenceAnswer.Skip) {
            val expected = row.text("decision")
            val reason = if (expected == "unavailable") AgentPlacementGate.UNAVAILABLE else expected
            assertEquals(reason, answer.reason.wire, row.text("fault"))
        }
    }
}
