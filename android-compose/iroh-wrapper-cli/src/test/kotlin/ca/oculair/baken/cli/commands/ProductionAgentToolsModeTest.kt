package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.wiring.AgentToolRegistryWiring
import ca.oculair.baken.data.canvas.CanvasRelayHost
import ca.oculair.baken.data.canvas.CanvasToolContract
import ca.oculair.baken.data.canvas.HostCanvasBackend
import ca.oculair.baken.data.canvas.HostCanvasTools
import ca.oculair.baken.data.canvas.InMemoryCanvasRelayStore
import ca.oculair.baken.data.canvas.InMemoryHostCanvasDirectory
import ca.oculair.baken.data.controller.extras.CustomIrohMessagingTool
import ca.oculair.baken.data.controller.extras.ToolAudience
import ca.oculair.baken.data.meridian.AgentToolsModePolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * letta-mobile-jna0o.9: `--agent-tools-mode` / `LETTA_AGENT_TOOLS_MODE` on the production host
 * registry (canvas + a2a), with per-agent overrides. native leaves the registry untouched.
 */
class ProductionAgentToolsModeTest {
    private fun production() = AgentToolRegistryWiring(
        binary = "/usr/local/bin/meridian",
        identityDir = null,
        addressStore = null,
        hostTools = InMemoryCanvasRelayStore().let { store ->
            HostCanvasTools.all(HostCanvasBackend(CanvasRelayHost(store, hostId = { "host" }), store, InMemoryHostCanvasDirectory()))
        },
    ).build()

    private fun policy(mode: String?, overrides: String? = null) = AgentToolsModePolicy.parse(mode, overrides).getOrThrow()

    private fun names(registry: ca.oculair.baken.data.controller.extras.ExternalToolRegistry, agentId: String?) =
        registry.advertisedToolsCommandGroups(audience = ToolAudience(agentId))?.flatMap { group -> group.tools.map { it.name } }

    @Test
    fun nativeIsTheDefaultAndLeavesTheRegistryUntouched() {
        val registry = production()
        assertSame(registry, policy(null).apply(registry))
        assertSame(registry, policy("native").apply(registry))
    }

    @Test
    fun metaAdvertisesOnlyTheMetaToolAndCliOnlyTheMailbox() {
        assertEquals(listOf("meridian"), names(policy("meta").apply(production()), "agent-a"))
        assertEquals(listOf("agent_mailbox"), names(policy("cli").apply(production()), "agent-a"))
    }

    @Test
    fun aPerAgentOverrideWinsOverTheHostDefault() {
        val registry = policy("native", "agent-meta=meta, agent-cli=cli").apply(production())
        val native = names(registry, "agent-a").orEmpty()
        assertTrue(CanvasToolContract.COMPOSE in native && CustomIrohMessagingTool.TOOL_NAME in native, "$native")
        assertEquals(listOf("meridian"), names(registry, "agent-meta"))
        assertEquals(listOf("agent_mailbox"), names(registry, "agent-cli"))
    }

    @Test
    fun anInvalidValueIsRefused() {
        assertTrue(AgentToolsModePolicy.parse("lazy", null).isFailure)
        assertTrue(AgentToolsModePolicy.parse("native", "agent-a").isFailure)
        assertTrue(AgentToolsModePolicy.parse("native", "agent-a=sometimes").isFailure)
    }
}
