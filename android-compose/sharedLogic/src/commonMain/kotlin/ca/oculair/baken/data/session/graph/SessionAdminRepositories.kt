package ca.oculair.baken.data.session.graph

import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.repository.CachedBlockRepository
import ca.oculair.baken.data.repository.CachedMcpServerRepository
import ca.oculair.baken.data.repository.CachedModelRepository
import ca.oculair.baken.data.repository.CachedProjectRepository
import ca.oculair.baken.data.repository.CachedProviderRepository
import ca.oculair.baken.data.repository.CachedRunRepository
import ca.oculair.baken.data.repository.IrohAdminRpcBlockSource
import ca.oculair.baken.data.repository.IrohAdminRpcMcpSource
import ca.oculair.baken.data.repository.IrohAdminRpcModelSource
import ca.oculair.baken.data.repository.IrohAdminRpcProjectSource
import ca.oculair.baken.data.repository.IrohAdminRpcProviderSource
import ca.oculair.baken.data.repository.IrohAdminRpcRunSource
import ca.oculair.baken.data.repository.IrohAdminRpcToolSource
import ca.oculair.baken.data.repository.ToolRepository
import ca.oculair.baken.data.repository.api.BlockRemoteSource
import ca.oculair.baken.data.repository.api.IBlockRepository
import ca.oculair.baken.data.repository.api.IMcpServerRepository
import ca.oculair.baken.data.repository.api.IModelRepository
import ca.oculair.baken.data.repository.api.IProjectRepository
import ca.oculair.baken.data.repository.api.IProviderRepository
import ca.oculair.baken.data.repository.api.IRunRepository
import ca.oculair.baken.data.repository.api.IToolRepository
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.api.McpServerRemoteSource
import ca.oculair.baken.data.repository.api.ModelRemoteSource
import ca.oculair.baken.data.repository.api.ProjectRemoteSource
import ca.oculair.baken.data.repository.api.ProviderRemoteSource
import ca.oculair.baken.data.repository.api.RunRemoteSource
import ca.oculair.baken.data.repository.api.ToolRemoteSource
import ca.oculair.baken.data.transport.api.IChannelTransport

/**
 * The admin repositories (MCP servers, models, projects, providers, runs; tools and memory blocks) a
 * session graph serves over an Iroh host's `admin_rpc`, built the same way for Android and desktop.
 * Each one asks its Iroh source first and falls back to its [AdminRemoteRoutes] entry, which production
 * leaves absent (the call then fails as an unsupported route).
 */
class SessionAdminRepositories internal constructor(
    val mcpServerRepository: IMcpServerRepository,
    val modelRepository: IModelRepository,
    val projectRepository: IProjectRepository,
    val providerRepository: IProviderRepository,
    val runRepository: IRunRepository,
    val toolRepository: IToolRepository,
    val blockRepository: IBlockRepository,
)

/** The non-Iroh backend seam for [SessionAdminRepositories]; every route is absent by default. */
class AdminRemoteRoutes(
    val mcpServers: RemoteRoute<McpServerRemoteSource> = RemoteRoute.Absent(SessionRoute.MCP_SERVERS),
    val models: RemoteRoute<ModelRemoteSource> = RemoteRoute.Absent(SessionRoute.MODELS),
    val projects: RemoteRoute<ProjectRemoteSource> = RemoteRoute.Absent(SessionRoute.PROJECTS),
    val providers: RemoteRoute<ProviderRemoteSource> = RemoteRoute.Absent(SessionRoute.PROVIDERS),
    val runs: RemoteRoute<RunRemoteSource> = RemoteRoute.Absent(SessionRoute.RUNS),
    val tools: RemoteRoute<ToolRemoteSource> = RemoteRoute.Absent(SessionRoute.TOOLS),
    val blocks: RemoteRoute<BlockRemoteSource> = RemoteRoute.Absent(SessionRoute.BLOCKS),
)

/**
 * The graph generation's admin repositories over [transport]. [settings] scopes the Iroh sources
 * (they serve only while the active backend is Iroh); without it no Iroh source is bound.
 */
fun SharedSessionGraph.adminRepositories(
    transport: IChannelTransport,
    settings: ISettingsRepository?,
    remotes: AdminRemoteRoutes = AdminRemoteRoutes(),
): SessionAdminRepositories {
    fun <T> iroh(source: (IChannelTransport, ISettingsRepository) -> T): T? = settings?.let { source(transport, it) }
    return SessionAdminRepositories(
        mcpServerRepository = CachedMcpServerRepository(remotes.mcpServers, iroh(::IrohAdminRpcMcpSource)),
        modelRepository = CachedModelRepository(remote = remotes.models, irohModelSource = iroh(::IrohAdminRpcModelSource)),
        projectRepository = CachedProjectRepository(remotes.projects, iroh(::IrohAdminRpcProjectSource)),
        providerRepository = CachedProviderRepository(remotes.providers, iroh(::IrohAdminRpcProviderSource)),
        runRepository = CachedRunRepository(remotes.runs, iroh(::IrohAdminRpcRunSource)),
        toolRepository = ToolRepository(remotes.tools, iroh(::IrohAdminRpcToolSource)),
        blockRepository = CachedBlockRepository(remotes.blocks, iroh { t, s -> IrohAdminRpcBlockSource(t, s) }),
    )
}
