package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.control.remote.PairedActions
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

@EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
class ScratchMoveTest {
    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun hostDesktopRoundTrip() = live { host, desktop ->
        val runtime = host.create()
        val id = AgentId(runtime.agentId)
        val source = host.route().host()
        source.adopt(id)
        val first = checkNotNull(source.placement(id).placement).epoch
        desktop.member.command("epoch ${id.value} ${first.n} ${first.claimant}")
        host.attach(runtime)
        val marker = UUID.randomUUID().toString().takeLast(12)
        host.member.dir.resolve("prompts.memory").writeText(marker)
        host.turn(runtime, "Save the move check marker in your memory")
        val prefix = host.member.history(runtime)
        assertEquals(marker, host.member.backend.resolve("memfs/${id.value}/memory/move_check.md").readText().trim())
        assertTrue(prefix.isNotEmpty())
        val opened = transfer(id, host, desktop)
        assertTrue(opened.n > first.n)
        assertEquals(prefix, desktop.member.history(runtime))
        // The native checkpoint commits pending memory writes. Compare the exported tip, not its parent.
        val memoryTip = host.member.memoryTip(id)
        assertEquals(memoryTip, desktop.member.memoryTip(id))
        assertEquals(marker, desktop.member.backend.resolve("memfs/${id.value}/memory/move_check.md").readText().trim())
        desktop.attach(runtime)
        val continuation = "Continue ${UUID.randomUUID()}"
        desktop.turn(runtime, continuation)
        val updated = desktop.member.history(runtime)
        assertEquals(prefix, updated.take(prefix.size))
        assertEquals(1, updated.drop(prefix.size).count { continuation in it })
        val prompt = desktop.member.log.readLines().single()
        assertTrue(marker in prompt && continuation in prompt)
        val returned = transfer(id, desktop, host)
        assertTrue(returned.n > opened.n)
        host.attach(runtime)
        assertEquals(updated, host.member.history(runtime))
        assertEquals(memoryTip, host.member.memoryTip(id))
    }

    private fun Member.memoryTip(agent: AgentId) = backend.resolve("memfs/${agent.value}/memory/.git/refs/heads/main")
        .readText().trim().also { check(it.matches(Regex("[a-f0-9]{40}"))) }

    private fun Member.history(runtime: AppServerRuntimeScope): List<String> {
        val key = "conversation:${runtime.conversationId}".encodeToByteArray()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        return backend.resolve("conversations/$encoded/messages.jsonl").readLines()
    }
}

internal suspend fun transfer(agent: AgentId, origin: ScratchDial, target: ScratchDial): ControlEpoch {
    val route = origin.route()
    val from = route.host()
    val to = target.route().host()
    val before = checkNotNull(from.placement(agent).placement).epoch
    val offer = from.targets(agent, before).targets.single { it.nodeId == to.core.hex }
    check(offer.online && checkNotNull(offer.check).reason == null) { "Prepare: ${offer.check?.reason}" }
    val picker = PairedActions(route, agent)
    picker.input().first()
    picker.moveNow(agent, to.core).getOrThrow()
    val opened = checkNotNull(from.placement(agent).redirectedEpoch(agent))
    target.member.command("epoch ${agent.value} ${opened.n} ${opened.claimant}")
    check(from.session.verifiedHolder(agent, to.session, opened, from.core.hex) === to.session)
    return opened
}

internal fun live(test: suspend (ScratchDial, ScratchDial) -> Unit) = runBlocking {
    withTimeout(4.minutes) {
        ScratchPair().use { pair ->
            pair.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = ScratchDial(scope, pair.host)
            val desktop = ScratchDial(scope, pair.desktop)
            try {
                host.open()
                desktop.open()
                test(host, desktop)
            } finally {
                host.close()
                desktop.close()
                scope.cancel()
            }
        }
    }
}
