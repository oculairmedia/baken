package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.cron.CronFenceServer
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.scratch.text
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

/** Ask the live loopback fence with the generation of this isolated owned child. Never print either credential. */
internal class FenceProbe(runtime: CoreNodeRuntimeBindings, private val gate: AgentPlacementGate) {
    private val session = checkNotNull(runtime.appServer.runningLaunch).environment.getValue("BAKEN_SCRATCH_CRON_SESSION")
    private val file = runtime.backendDir().resolve(CronFenceServer.FILE_NAME)

    suspend fun deny(agent: AgentId) {
        if (gate.admission(agent) == InputAdmission.Admit) error("old local writer ran")
        for (action in listOf("admit", "start")) {
            if (ask(agent, action) != "skip") error("old scheduled writer ran")
        }
    }

    fun queue(agent: AgentId) {
        check(ask(agent, "admit") == "admit")
        val stale = UUID.randomUUID().toString()
        check(ask(agent, "settle", stale) == "denied")
        check(ask(agent, "start", stale) == "skip")
    }

    private fun ask(agent: AgentId, action: String, generation: String = session): String {
        val fence = Json.parseToJsonElement(file.readText()).jsonObject
        val line = buildJsonObject {
            put("op", "cron_fence_v1")
            put("token", fence.text("token"))
            put("session", generation)
            put("action", action)
            put("agent_id", agent.value)
            putJsonArray("occurrence_ids") { add(JsonPrimitive("trial@0")) }
        }
        return Socket("127.0.0.1", fence.text("port").toInt()).use { socket ->
            socket.soTimeout = 2_000
            socket.getOutputStream().write("$line\n".encodeToByteArray())
            Json.parseToJsonElement(socket.getInputStream().bufferedReader().readLine()).jsonObject.text("decision")
        }
    }
}

@EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
class ManagedFenceTest {
    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun oldWriterNeverRuns() = live { host, desktop ->
        val runtime = host.create()
        val agent = AgentId(runtime.agentId)
        host.member.command("deny ${agent.value}")
        val origin = host.route().host()
        origin.adopt(agent)
        val before = checkNotNull(origin.placement(agent).placement).epoch
        desktop.member.command("epoch ${agent.value} ${before.n} ${before.claimant}")
        host.attach(runtime)
        transfer(agent, host, desktop)
        host.member.command("deny ${agent.value}")
        val refusal = host.input(runtime, "old writer must not run")
        assertFalse(refusal.accepted)
        assertEquals("not_holder: agent lives on ${desktop.member.id}", refusal.error)
        desktop.member.command("queue ${agent.value}")
        supervisorScope {
            val moving = async { transfer(agent, desktop, host) }
            desktop.member.command("moving ${agent.value}")
            desktop.member.crash()
            moving.cancelAndJoin()
            assertTrue(moving.isCancelled)
        }
        host.member.command("deny ${agent.value}")
        assertFalse(host.input(runtime, "no implicit recovery").accepted)
        assertTrue(!host.member.log.exists() || host.member.log.length() == 0L)
    }
}
