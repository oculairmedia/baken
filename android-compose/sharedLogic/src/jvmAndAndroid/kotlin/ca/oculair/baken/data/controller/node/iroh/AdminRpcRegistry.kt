package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.node.info.NodeInfoService
import ca.oculair.baken.data.node.info.NodeInfoWire
import ca.oculair.baken.data.node.info.NodeRuntimeFacts
import ca.oculair.baken.data.plugin.catalog.PluginAdminRpc
import kotlinx.serialization.json.JsonPrimitive

/**
 * The two non-shim read sources available to admin handlers.
 *
 *  - [nativeClient]: the App Server v2 protocol — the owner of every
 *    runtime-scoped operation and of every admin WRITE that has a native
 *    command.
 *  - [localBackendStore]: a READ-ONLY reader over the letta-code on-disk
 *    backend. It is the owner for admin READS the App Server exposes
 *    no command for and that lettashim itself served by reading this same
 *    store (runs/steps, agent context, memory blocks). Never used for writes:
 *    the epic forbids a second writer against one local-backend root.
 */
data class NativeReadTiers(
    val nativeClient: ca.oculair.baken.data.transport.appserver.AppServerClient? = null,
    val localBackendStore: LocalBackendAdminStore? = null,
    /** Agent metadata the App Server drops; see [AgentMetadataSidecar]. Null keeps pass-through. */
    val agentMetadata: AgentMetadataSidecar? = null,
    /** Pushes `agent_updated` to connected clients after agent writes; null sends nothing. */
    val agentChanges: AgentChangeNotifier? = null,
    /** Pushes `conversation_updated` to connected clients after conversation writes; null sends nothing. */
    val conversationChanges: ConversationChangeNotifier? = null,
    /** Serves `logical_message_id` / `turn_id` on `message.list` rows; null serves rows as stored. */
    val turnIdentity: ca.oculair.baken.data.runtime.TurnIdentityLedger? = null,
) {
    internal var discoveryScope: kotlinx.coroutines.CoroutineScope? = null
}

/** Admin RPC handlers a platform adds to the router: the JVM host's plugin runtime. */
fun interface AdminRpcRoutes {
    fun register(router: AdminRpcRouter)
}

object AdminRpcRegistry {
    val canonicalMethods: Set<String> = setOf(
        "toolset.update",
        "conversation.list",
        "conversation.list_agent",
        // P2.6 (audit): conversation.get is registered by ConversationAdminHandlers
        // but was missing here, so the canonical/registered assertion passed only
        // by accident (it compares against the full router set).
        "conversation.get",
        // letta-mobile-57cta: manual compaction relay (ConversationCompactHandlers).
        "conversation.compact",
        // letta-mobile-joigh: context-limit relay (ConversationContextLimitHandlers).
        "conversation.context_limit",
        // letta-mobile-by4vm.51: system-prompt recompile relay (ConversationRecompileHandlers).
        "conversation.recompile",
        // letta-mobile-iczm7: dreaming (ReflectionAdminHandlers).
        "reflection.get",
        "reflection.set",
        "reflection.run",
        "message.list",
        "message.get",
        "tool_return.get",
        "goal.get",
        "goal.command",
        "slash_command.list",
        "slash_command.list_agent",
        "slash_command.execute",
        "skill.list",
        "skill.list_agent",
        "skill.install",
        "skill.uninstall",
        "tool.list",
        "tool.get",
        "tool.create",
        "tool.update",
        "tool.delete",
        "tool.attach",
        "tool.detach",
        "agent.list",
        "agent.count",
        "subagent.list",
        "subagent.todos",
        "subagent.dismiss",
        "health.check",
        NodeInfoWire.METHOD,
        "run.record", "lease.upsert", "lease.list",
        "approval.submit",
        "monitor.stop",
        "mailbox.list", "mailbox.read", "mailbox.claim",
        "project.list",
        "project.get",
        "project.beadsRemoteStatus",
        "project.provisionBeadsRemote",
        "project.create",
        "project.update",
        "project.archive",
        "project.delete",
    ) + PluginAdminRpc.METHODS

    fun buildRouter(
        services: AdminRpcHostServices = AdminRpcHostServices(),
        pairing: AdminRpcPairing = AdminRpcPairing(),
        native: AdminRpcNativeSources = AdminRpcNativeSources(),
        notifications: AdminRpcNotifications = AdminRpcNotifications(),
    ): AdminRpcRouter {
        val router = AdminRpcRouter()

        // Constructed only when a backend root is explicitly configured, and
        // read-only by construction (see LocalBackendAdminStore).
        val localBackendStore = native.localBackendDir
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { LocalBackendAdminStore(java.io.File(it)) }.getOrNull() }
        // Beside the store it annotates, but written only by Meridian (the store stays read-only).
        val agentMetadata = native.localBackendDir
            ?.takeIf { it.isNotBlank() }
            ?.let { AgentMetadataSidecar.inLocalBackend(java.io.File(it)) }
        val tiers = NativeReadTiers(
            native.nativeClient, localBackendStore, agentMetadata,
            notifications.agentChanges, notifications.conversationChanges, notifications.turnIdentity,
        ).also { it.discoveryScope = services.discoveryScope }

        registerCatalogRoutes(router, services, native, tiers)
        registerSessionRoutes(router, services, pairing, notifications)
        registerRuntimeRoutes(router, native, tiers)
        registerHostRoutes(router, services)

        router.requireNonEmpty()
        val requiredMethods = canonicalMethods
        val missingMethods = when (val source = services.subagentRegistrySource) {
            null -> requiredMethods - subagentMethods
            is ControllerSubagentRegistrySource -> if (source.registry.supportsDurableDismissal &&
                source.changeListener != null) requiredMethods else requiredMethods - "subagent.dismiss"
            else -> requiredMethods - "subagent.dismiss"
        } - router.registeredMethods
        check(missingMethods.isEmpty()) {
            "Admin RPC registry missing canonical methods: ${missingMethods.sorted().joinToString(", ")}"
        }

        return router
    }

    val subagentMethods: Set<String> = setOf("subagent.list", "subagent.todos", "subagent.dismiss")

    /** Agents, conversations, projects, models, tools and skills: the catalog routes, in registration order. */
    private fun registerCatalogRoutes(
        router: AdminRpcRouter,
        services: AdminRpcHostServices,
        native: AdminRpcNativeSources,
        tiers: NativeReadTiers,
    ) {
        HealthAdminHandlers.register(router, services.controller)
        val modelExposure = modelExposureStore(native.modelExposureFile)
        registerNodeInfo(router, services, native.nativeClient, modelExposure)
        AgentAdminHandlers.register(router, services.controller, tiers)
        SubagentAdminHandlers.register(router, services.subagentRegistrySource)
        ConversationAdminHandlers.register(router, tiers, controller = services.controller)
        ProjectAdminHandlers.register(router, services.vibesyncBaseUrl?.trimEnd('/'))
        registerBeads(router, services)
        RunAdminHandlers.register(router, tiers.localBackendStore)
        ArchiveAdminHandlers.register(router)
        IdentityAdminHandlers.register(router)
        ModelAdminHandlers.register(router, tiers, modelExposure)
        ScheduleAdminHandlers.register(router, native.nativeClient)
        ToolAdminHandlers.register(router, tiers.localBackendStore, native.nativeClient)
        McpAdminHandlers.register(router)
        // letta-mobile-by4vm.84: goals have no App Server owner; slash commands come from device status.
        GoalAdminHandlers.register(router)
        val slashCatalog = native.slashCommands ?: native.nativeClient?.let { NativeSlashCommandCatalog() }
        SlashCommandAdminHandlers.register(router, slashCatalog, native.nativeClient)
        SkillAdminHandlers.register(
            router,
            nativeClient = native.nativeClient,
            controller = services.controller,
            skillsListing = native.skillsListing,
        )
    }

    /** Approvals, permission modes and pairing use the existing host contexts. */
    private fun registerSessionRoutes(
        router: AdminRpcRouter,
        services: AdminRpcHostServices,
        pairing: AdminRpcPairing,
        notifications: AdminRpcNotifications,
    ) {
        ApprovalAdminHandlers.register(router, services.controller)
        // letta-mobile-bzvro.40: the conversation's permission mode for Iroh clients.
        PermissionModeAdminHandlers.register(router, services.controller, notifications.permissionModes)
        PairingAdminHandlers.register(router, pairing.pairingService, pairing.pairingQr)
    }

    /** Native runtime controls and records share the existing read tiers. */
    private fun registerRuntimeRoutes(router: AdminRpcRouter, native: AdminRpcNativeSources, tiers: NativeReadTiers) {
        val wrapperRecords = native.wrapperRecords
            ?: ca.oculair.baken.data.controller.node.iroh.records.FileWrapperRecordStore()
        registerRunRecordHandlers(router, wrapperRecords)
        native.mailboxStore?.let { registerMailboxHandlers(router, it) }
            ?: CapabilityUnavailable.denyFailClosed(router, mailboxMethods, "mailbox host store")
        registerMonitorStop(router, native.nativeClient)
        CronAdminHandlers.register(router, native.nativeClient, wrapperRecords)
        ReflectionAdminHandlers.register(router, native.nativeClient)
        // letta-mobile-bzvro.37: MemFS / secrets / workspace files for Iroh clients.
        WorkspaceAdminHandlers.register(router, native.nativeClient)
        // letta-mobile-57cta: manual compaction for Iroh clients (execute_command / conversation_compact).
        ConversationCompactHandlers.register(router, tiers.nativeClient, tiers.localBackendStore)
        // letta-mobile-joigh: the context limit for Iroh clients (execute_command context-limit).
        ConversationContextLimitHandlers.register(router, native.nativeClient)
        // letta-mobile-by4vm.51: /recompile for Iroh clients (conversation_recompile).
        ConversationRecompileHandlers.register(router, native.nativeClient)
    }

    /** Host-supplied route families: the plugin host, the canvas mount routes and the secret request routes. */
    private fun registerHostRoutes(router: AdminRpcRouter, services: AdminRpcHostServices) {
        services.pluginRoutes?.register(router)
            ?: CapabilityUnavailable.register(router, PluginAdminRpc.METHODS, "plugin host")
        // All six canvas mount routes or none, never under the anonymous policy.
        services.canvasMountRoutes?.register(router)
        // All six secret request routes or none, never under the anonymous policy or without a keystore.
        services.secretRequestRoutes?.register(router)
    }

    /**
     * `node.info`: what this node is, for clients and peer nodes to judge compatibility. Answered by every node, with
     * or without an App Server (the runtime's fields then read unknown); the models are the ones `model.list` shows.
     * The core binding is the router's [AdminRpcRouter.coreBinding], read on every call.
     */
    private fun registerNodeInfo(
        router: AdminRpcRouter,
        services: AdminRpcHostServices,
        nativeClient: ca.oculair.baken.data.transport.appserver.AppServerClient?,
        exposure: ModelExposureStore,
    ) {
        val runtime = NodeRuntimeFacts.of(
            lettaCodeVersion = { nativeClient?.serverInfo?.value?.lettaCodeVersion },
            models = { if (nativeClient == null) emptyList() else ModelAdminHandlers.exposedHandles(nativeClient, exposure) },
        )
        val service = NodeInfoService(services.nodeFacts, runtime) { router.coreBinding?.invoke() }
        router.registerScoped(NodeInfoWire.METHOD) { params, context ->
            when {
                params == null || "move_check" !in params -> service.readJson()
                params.size != 1 || params["move_check"] != JsonPrimitive(true) -> adminError("invalid_params")
                else -> router.moveCheckCounters?.invoke(context) ?: adminError("permission_denied")
            }
        }
    }

    private fun registerBeads(router: AdminRpcRouter, services: AdminRpcHostServices) {
        if (!services.beadsBaseUrl.isNullOrBlank()) {
            services.beadsRoutes?.register(router)
            router.featureCapabilities += router.registeredMethods.filter { it.startsWith("beads.") }
        }
    }

    private fun modelExposureStore(path: String?): ModelExposureStore =
        path?.takeIf { it.isNotBlank() }
            ?.let { FileModelExposureStore(java.io.File(it)) }
            ?: InMemoryModelExposureStore()
}
