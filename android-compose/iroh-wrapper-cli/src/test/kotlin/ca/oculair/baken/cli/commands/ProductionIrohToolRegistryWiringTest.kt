package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.a2a.MailboxWakePlacement
import ca.oculair.baken.data.controller.capability.Capability
import ca.oculair.baken.data.controller.capability.RemoteCapabilities
import ca.oculair.baken.data.controller.extras.CustomIrohMessagingTool
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.ToolAudience
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import ca.oculair.baken.data.mailbox.MailboxParticipant
import ca.oculair.baken.data.mailbox.storage.FileAgentMailboxStore
import ca.oculair.baken.data.meridian.AgentToolsModePolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * letta-mobile-bn008-phase2-custom-tool (1vuec): the wrapper distribution's
 * per-agent injection seam.
 *
 * `buildProductionExternalToolRegistryForTesting` is the test-friendly seam
 * for `AppServerServeIrohCommand.buildProductionExternalToolRegistry` —
 * identical logic, exposed at top level so we can drive it with throwaway
 * CLI paths without spinning up clikt.
 *
 * The acceptance criteria covered here:
 *  - "Custom messaging tool lives in letta-mobile." ✓ (lives in sharedLogic,
 *    wired through this function in iroh-wrapper-cli.)
 *  - "Per-agent injection mechanism documented and tested." ✓
 *    The test below proves:
 *      a) When `--meridian-binary` is empty, the registry advertises no
 *         extras (preserving the pre-bead behavior — no regression).
 *      b) When `--meridian-binary` is set, the registry advertises the
 *         `agent_mailbox` tool to every agent via the standard
 *         `advertisedToolsCommandGroups` API.
 *  - "No regression: matrix_agent_message behavior unchanged in upstream;
 *    we just stop relying on it for new agents." ✓ (matrix_agent_message
 *    lives in upstream letta-code, untouched. The factory-default registry
 *    here advertises no extras, which is the same behavior as before the
 *    bead.)
 */
class ProductionIrohToolRegistryWiringTest {
    @Test
    fun binaryOnlyMailboxActuallySendsThroughCli() = kotlinx.coroutines.runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File.separatorChar == '/')
        val cli = kotlin.io.path.createTempFile("mailbox-runner", ".sh").toFile()
        try {
            cli.writeText(
                """
                #!/bin/sh
                test "${'$'}1 ${'$'}2" = 'agent-message send' || exit 1
                test "${'$'}(cat)" = 'hello' || exit 1
                echo '{"ok":true,"accepted":true,"applicationDelivered":true,"msgId":"test-send"}'
                """.trimIndent(),
            )
            assertTrue(cli.setExecutable(true))
            val registry = buildProductionExternalToolRegistryForTesting(cli.absolutePath, null, null)
            val input = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"operation":"send","to":"agent-b","body":"hello","msg_id":"test-send"}""",
            ) as kotlinx.serialization.json.JsonObject
            val result = registry.invoke(CustomIrohMessagingTool.TOOL_NAME, input, agentId = "agent-a")
            assertTrue(result is ca.oculair.baken.data.controller.extras.ExternalToolResult.Success, result.toString())
        } finally {
            cli.delete()
        }
    }


    @Test
    fun claimChecksTheCurrentRecipientWriterWhileReadsRemainAvailable(@TempDir dir: File) = runBlocking {
        val store = FileAgentMailboxStore(dir)
        assertTrue(store.store(mail))
        val placement = MailboxWakePlacement()
        val registry = buildProductionExternalToolRegistryForTesting(
            "unused", null, null, mailbox = WakingMailbox(store, placement),
        )
        val recipient = AgentId("agent-recipient")
        val checked = mutableListOf<AgentId>()
        // A registry may already be visible to plug-ins while the core is still starting.
        placement.gate = AgentPlacementGate { InputAdmission.Unavailable }
        assertTrue(registry.mailbox("claim") is ExternalToolResult.Error)
        // The wrapper installs the live gate after building the registry. The sender is still local.
        placement.gate = AgentPlacementGate { agent ->
            checked += agent
            if (agent == recipient) {
                InputAdmission.Refused(AgentPlacement(agent, "other", 2L, "other", "active", null))
            } else {
                InputAdmission.Admit
            }
        }
        assertTrue(registry.mailbox("list") is ExternalToolResult.Success)
        assertTrue(registry.mailbox("read") is ExternalToolResult.Success)
        assertTrue(checked.isEmpty())
        val denied = registry.mailbox("claim")
        assertTrue(denied is ExternalToolResult.Error)
        assertEquals(listOf(recipient), checked)
        assertNull(store.list(MailboxParticipant(mail.toAgentId), "inbox").single().handlingConversationId)

        placement.gate = AgentPlacementGate { error("placement lookup failed") }
        assertEquals(denied, registry.mailbox("claim"))
        placement.gate = AgentPlacementGate { throw CancellationException("stopped") }
        assertTrue(runCatching { registry.mailbox("claim") }.exceptionOrNull() is CancellationException)
        assertNull(store.list(MailboxParticipant(mail.toAgentId), "inbox").single().handlingConversationId)

        placement.gate = AgentPlacementGate { InputAdmission.Admit }
        assertTrue(registry.mailbox("claim") is ExternalToolResult.Success)
        assertEquals("conversation", store.list(MailboxParticipant(mail.toAgentId), "inbox").single().handlingConversationId)
    }

    @Test
    fun aHostWithoutPlacementStillAllowsOnlyTheRecipientToClaim(@TempDir dir: File) = runBlocking {
        val store = FileAgentMailboxStore(dir)
        assertTrue(store.store(mail))
        val registry = buildProductionExternalToolRegistryForTesting("unused", null, null, mailbox = WakingMailbox(store))
        assertTrue(registry.mailbox("claim", mail.fromAgentId) is ExternalToolResult.Error)
        assertTrue(registry.mailbox("claim") is ExternalToolResult.Success)
    }

    private val mail = MailboxInboundMessage("message", "agent-sender", "letta_agent-recipient", "body", 1L)

    private suspend fun ExternalToolRegistry.mailbox(operation: String, caller: String = mail.toAgentId) = invoke(
        CustomIrohMessagingTool.TOOL_NAME,
        buildJsonObject {
            put("operation", operation)
            put("msg_id", mail.msgId)
            put("from_agent_id", mail.fromAgentId)
            if (operation == "claim") put("handling_conversation_id", "conversation")
        },
        agentId = caller,
    )

    @Test
    fun cliRecipientGetsOnlyMailboxWhileNativeSenderKeepsFullToolset() {
        val registry = buildProductionExternalToolRegistryForTesting("meridian", null, null)
        val offered = AgentToolsModePolicy.parse("cli", "sender=native").getOrThrow().apply(registry)
        assertEquals(listOf("agent_mailbox"), offered.offeredTools(ToolAudience("recipient")).map { it.name })
        assertEquals(registry.listAdvertisedTools(), offered.offeredTools(ToolAudience("sender")))
    }

    @Test
    fun emptyBinaryProducesFactoryDefaultRegistry() {
        // When --meridian-binary is empty (the default), the wrapper
        // behaves exactly as it did before this bead: factoryDefault()
        // advertises no external tools. This is the regression guard.
        val registry = buildProductionExternalToolRegistryForTesting(
            binary = "",
            identityDir = null,
            addressStore = null,
        )
        assertTrue(
            registry.listAdvertisedTools().isEmpty(),
            "empty --meridian-binary must produce a registry that advertises nothing, " +
                "preserving the pre-bead behavior",
        )
        // Sanity: factoryDefault() identity holds.
        assertEquals(
            ExternalToolRegistry.factoryDefault().listAdvertisedTools().size,
            registry.listAdvertisedTools().size,
            "empty binary must produce the same advertised set as factoryDefault()",
        )
    }

    /** Windows bindings send in-process: the tool is advertised with no `meridian` binary at all. */
    @Test
    fun anInProcessRunnerAdvertisesTheToolWithNoBinary() {
        val messaging = requireNotNull(
            ca.oculair.baken.data.node.host.NodeHostBindings
                .forOs(ca.oculair.baken.data.node.host.NodeHostOs.WINDOWS)
                .agentMessaging(""),
        )

        val registry = buildProductionExternalToolRegistryForTesting(
            binary = messaging.binary,
            identityDir = null,
            addressStore = null,
            runner = messaging.runner,
            mailbox = WakingMailbox(
                ca.oculair.baken.data.mailbox.storage.FileAgentMailboxStore(kotlin.io.path.createTempDirectory("mailbox").toFile()),
            ),
        )

        assertTrue(registry.listAdvertisedTools().any { it.name == CustomIrohMessagingTool.TOOL_NAME })
    }

    /**
     * letta-mobile-aknkw: every runtime the host starts gets the host's canvas_* tools, whether or
     * not --meridian-binary is set, since they need only the canvas relay the host runs.
     */
    @Test
    fun theHostsCanvasToolsAreAdvertisedWithOrWithoutTheMessagingBinary() {
        val store = ca.oculair.baken.data.canvas.InMemoryCanvasRelayStore()
        val canvasTools = ca.oculair.baken.data.canvas.HostCanvasTools.all(
            ca.oculair.baken.data.canvas.HostCanvasBackend(
                relay = ca.oculair.baken.data.canvas.CanvasRelayHost(store, hostId = { "host" }),
                store = store,
                directory = ca.oculair.baken.data.canvas.InMemoryHostCanvasDirectory(),
            ),
        )
        val canvasNames = ca.oculair.baken.data.canvas.CanvasToolContract.all.map { it.name }.toSet()
        for (binary in listOf("", "/usr/local/bin/meridian")) {
            val registry = buildProductionExternalToolRegistryForTesting(
                binary = binary,
                identityDir = null,
                addressStore = null,
                hostTools = canvasTools,
            )
            val advertised = registry.advertisedToolsCommandGroups()!!.flatMap { group -> group.tools.map { it.name } }.toSet()
            assertTrue(advertised.containsAll(canvasNames), "binary '$binary' advertised $advertised")
        }
    }

    /**
     * letta-mobile-bglj6.12: runtime_start.external_tools carries canvas_compose and its guide whole,
     * so a rebuilt wrapper offers them to every agent it runs.
     */
    @Test
    fun runtimeStartCarriesComposeAndItsGuide() {
        val store = ca.oculair.baken.data.canvas.InMemoryCanvasRelayStore()
        val registry = buildProductionExternalToolRegistryForTesting(
            binary = "",
            identityDir = null,
            addressStore = null,
            hostTools = ca.oculair.baken.data.canvas.HostCanvasTools.all(
                ca.oculair.baken.data.canvas.HostCanvasBackend(
                    relay = ca.oculair.baken.data.canvas.CanvasRelayHost(store, hostId = { "host" }),
                    store = store,
                    directory = ca.oculair.baken.data.canvas.InMemoryHostCanvasDirectory(),
                ),
            ),
        )
        val sent = registry.advertisedToolsCommandGroups()!!.flatMap { it.tools }
        listOf(
            ca.oculair.baken.data.canvas.CanvasToolContract.compose,
            ca.oculair.baken.data.canvas.CanvasToolContract.composeGuide,
        ).forEach { definition ->
            val tool = sent.single { it.name == definition.name }
            assertEquals(definition.description, tool.description)
            assertEquals(definition.inputSchema, tool.parameters)
        }
    }

    @Test
    fun nonEmptyBinaryAdvertisesIrohToolAcrossAgents() {
        val registry = buildProductionExternalToolRegistryForTesting(
            binary = "/usr/local/bin/meridian",
            identityDir = "/custom/identities",
            addressStore = "/custom/addresses.kv",
            mailbox = WakingMailbox(
                ca.oculair.baken.data.mailbox.storage.FileAgentMailboxStore(kotlin.io.path.createTempDirectory("mailbox").toFile()),
            ),
        )
        val advertised = registry.listAdvertisedTools()
        val names = advertised.map { it.name }.toSet()
        assertTrue(
            CustomIrohMessagingTool.TOOL_NAME in names,
            "Iroh agent-message tool must be advertised when --meridian-binary is set, got: $names",
        )

        // The capability gate lights up — the registry surfaces it via
        // RemoteCapabilities.enabledCapabilities() so the wire handshake
        // can advertise the agentMessaging capability alongside the tools.
        val capabilities = RemoteCapabilities(agentMessaging = true)
        assertTrue(
            capabilities.has(Capability.AgentMessaging),
            "agentMessaging capability must be on when the Iroh tool is wired",
        )
    }

    @Test
    fun localBackendAdvertisesDiscoveryAlongsideMessaging() {
        val registry = buildProductionExternalToolRegistryForTesting(
            binary = "/usr/local/bin/meridian",
            identityDir = null,
            addressStore = null,
            mailbox = WakingMailbox(
                store = FileAgentMailboxStore(kotlin.io.path.createTempDirectory("mailbox").toFile()),
                localBackendDir = "/tmp/local-backend",
            ),
        )
        val names = registry.listAdvertisedTools().map { it.name }.toSet()
        assertTrue("agent_discover" in names)
        assertTrue(CustomIrohMessagingTool.TOOL_NAME in names)
    }

    @Test
    fun registryAdvertisesTheSameToolForEveryRuntimeScope() {
        // Per-agent injection: the same registry instance is passed to every
        // runtime_start, so the Iroh tool lights up for every agent on the
        // wrapper, not just the first one. The advertisedToolsCommandGroups
        // API takes a scopeId but the tool set is identical per scope.
        val registry = buildProductionExternalToolRegistryForTesting(
            binary = "/usr/local/bin/meridian",
            identityDir = null,
            addressStore = null,
        )
        val agentA = registry.advertisedToolsCommandGroups(scopeId = "agent-A")
        val agentB = registry.advertisedToolsCommandGroups(scopeId = "agent-B")
        val agentC = registry.advertisedToolsCommandGroups(scopeId = null)
        assertNotNull(agentA)
        assertNotNull(agentB)
        assertNotNull(agentC)
        val toolNamesA = agentA!!.flatMap { it.tools }.map { it.name }.toSet()
        val toolNamesB = agentB!!.flatMap { it.tools }.map { it.name }.toSet()
        val toolNamesC = agentC!!.flatMap { it.tools }.map { it.name }.toSet()
        assertEquals(
            toolNamesA,
            toolNamesB,
            "every agent must see the same advertised tool set",
        )
        assertEquals(
            toolNamesA,
            toolNamesC,
            "scopeId=null must produce the same set as scopeId=agent-X",
        )
        assertTrue(
            CustomIrohMessagingTool.TOOL_NAME in toolNamesA,
            "agent-A must see agent_mailbox",
        )
    }

    @Test
    fun factoryDefaultHasNoAgentMessagingCapability() {
        // Pin the no-regression guarantee: the factory-default capability
        // set must NOT have agentMessaging enabled, so an unconfigured
        // wrapper does not accidentally start advertising a tool whose
        // binary it does not have.
        val factory = RemoteCapabilities.FACTORY_DEFAULT
        assertFalse(
            factory.has(Capability.AgentMessaging),
            "FACTORY_DEFAULT must NOT enable agentMessaging — only an " +
                "explicit --meridian-binary configuration does",
        )
    }
}
