package ca.oculair.baken.di

import ca.oculair.baken.data.memory.memfs.AppServerMemfsSource
import ca.oculair.baken.data.memory.memfs.MemfsSource
import ca.oculair.baken.data.secrets.AgentSecretsFeature
import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.AppServerAgentSecretsSource
import ca.oculair.baken.data.session.SessionManager
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.workspace.AppServerWorkspaceFileSource
import ca.oculair.baken.data.workspace.WorkspaceFileSource
import ca.oculair.baken.data.workspace.relay.WorkspaceClientRoute
import ca.oculair.baken.data.workspace.relay.WorkspaceRelayCall
import ca.oculair.baken.ui.shell.pages.ShellLibrarySources
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import javax.inject.Singleton
import kotlinx.coroutines.flow.emptyFlow

/**
 * letta-mobile-bzvro.37: the agent-workspace sources (MemFS browser, file mentions and viewer,
 * secrets vault) over the session's Iroh connection, whose host relays them to its App Server.
 * The sources and their page controllers live in sharedLogic, the same ones desktop binds; this
 * module only binds them. Nothing here persists a value: the secrets vault stays server-side and
 * behind [AgentSecretsFeature.Android] (off).
 */
@Module
@InstallIn(SingletonComponent::class)
object WorkspaceModule {
    @Provides
    @Singleton
    fun provideWorkspaceClientRoute(transport: IChannelTransport, sessionManager: SessionManager): WorkspaceClientRoute =
        // Only an Iroh session has a host that relays; on any other the pages show NO_CONNECTION
        // rather than the transport's raw "admin_rpc is not supported".
        WorkspaceClientRoute(
            relay = {
                if (sessionManager.current.channelTransport is IrohChannelTransport) {
                    WorkspaceRelayCall.overTransport { transport }
                } else {
                    null
                }
            },
        )

    /** The relay pushes no `memory_updated`; the page refreshes on demand. */
    @Provides
    fun provideMemfsSource(route: WorkspaceClientRoute): MemfsSource =
        AppServerMemfsSource(client = route::client, events = emptyFlow(), requestId = ::requestId)

    /** letta-mobile-ckmub.2: what the shell's library pages read besides the session graph (Home's pins, MemFS). */
    @Provides
    fun provideShellLibrarySources(settings: SecureSettingsStore, memfs: MemfsSource): ShellLibrarySources =
        ShellLibrarySources(settings, memfs)

    @Provides
    fun provideWorkspaceFileSource(route: WorkspaceClientRoute): WorkspaceFileSource =
        AppServerWorkspaceFileSource(client = route::client, requestId = ::requestId)

    @Provides
    fun provideAgentSecretsSource(route: WorkspaceClientRoute): AgentSecretsSource =
        AppServerAgentSecretsSource(client = route::client, requestId = ::requestId)

    @Provides
    fun provideAgentSecretsFeature(): AgentSecretsFeature = AgentSecretsFeature.Android

    private fun requestId(operation: String): String = "android-$operation-${UUID.randomUUID()}"
}
