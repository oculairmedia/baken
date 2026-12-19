package ca.oculair.baken.di

import ca.oculair.baken.channel.NotificationDeliveryCoordinator
import ca.oculair.baken.channel.ChannelNotificationPublisher
import ca.oculair.baken.channel.ChannelSyncStateStore
import ca.oculair.baken.channel.IChannelNotificationPublisher
import ca.oculair.baken.channel.IChannelSyncStateStore
import ca.oculair.baken.chat.BuildConfigChatClientVersionProvider
import ca.oculair.baken.data.canvas.CanvasDocumentStore
import ca.oculair.baken.data.canvas.storedBoardsRelayClient
import ca.oculair.baken.data.channel.NotificationDelivery
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.backend.AppServerRouteUnavailable
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.ConversationListingFactory
import ca.oculair.baken.data.chat.conversations.listing.repositoryConversationListingFactory
import ca.oculair.baken.data.session.BackendScopedCache
import ca.oculair.baken.data.repository.BugReportRepository
import ca.oculair.baken.data.repository.IrohAdminRpcApprovalSource
import ca.oculair.baken.data.repository.IrohAdminRpcProjectSource
import ca.oculair.baken.data.repository.MessageRepository
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.data.repository.SlashCommandRepository
import ca.oculair.baken.data.repository.api.IAllConversationsRepository
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IBlockRepository
import ca.oculair.baken.data.repository.api.IBugReportRepository
import ca.oculair.baken.data.repository.api.IConversationInspectorMessageRepository
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.repository.api.ICronRepository
import ca.oculair.baken.data.repository.api.ISelfTodoRepository
import ca.oculair.baken.data.repository.api.ISlashCommandRepository
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.repository.api.IMcpServerRepository
import ca.oculair.baken.data.repository.api.IMessageRepository
import ca.oculair.baken.data.repository.api.IModelRepository
import ca.oculair.baken.data.repository.api.IProjectRepository
import ca.oculair.baken.data.repository.api.IProviderRepository
import ca.oculair.baken.data.repository.api.IRunRepository
import ca.oculair.baken.data.repository.api.IScheduleRepository
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.api.IToolRepository
import ca.oculair.baken.data.session.SessionManager
import ca.oculair.baken.data.session.SessionScopedChannelTransport
import ca.oculair.baken.data.session.scopedAgentRepository
import ca.oculair.baken.data.session.scopedAllConversationsRepository
import ca.oculair.baken.data.session.sessionBackendScopedCaches
import ca.oculair.baken.data.session.sessionScoped
import ca.oculair.baken.data.timeline.IrohAdminRpcTimelineTransport
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.feature.chat.coordination.ChatClientVersionProvider
import ca.oculair.baken.platform.storage.AndroidAppPrivateStorageRootProvider
import ca.oculair.baken.platform.storage.AndroidSafStorageGrantStore
import ca.oculair.baken.platform.storage.AppPrivateStorageRootProvider
import ca.oculair.baken.platform.storage.SafStorageGrantStore
import ca.oculair.baken.platform.systemaccess.AndroidSystemAccessEnvironment
import ca.oculair.baken.platform.systemaccess.DefaultSystemAccessCapabilityRegistry
import ca.oculair.baken.platform.systemaccess.SystemAccessCapabilityRegistry
import ca.oculair.baken.platform.systemaccess.SystemAccessEnvironment
import ca.oculair.baken.runtime.actions.DeviceActionCommandRunner
import ca.oculair.baken.runtime.actions.DeviceActionExternalTool
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutTool
import ca.oculair.baken.startup.AppStartupActions
import ca.oculair.baken.startup.DefaultAppStartupActions
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AppModule {
    companion object {
        @Provides
        fun provideRemoteNodeSessions(): ca.oculair.baken.data.transport.iroh.RemoteNodeSessionOpener =
            ca.oculair.baken.data.node.remoteNodeSessions

        @Provides
        fun provideConversationListingFactory(): ConversationListingFactory = repositoryConversationListingFactory()

        @Provides
        @Singleton
        fun provideWsChatBridge(transport: IChannelTransport): WsChatBridge = WsChatBridge(transport)

        @Provides
        @Singleton
        // Only device actions and the shell layout are this phone's to answer. canvas_* is the Iroh host's: it
        // offers them on every runtime it serves, backed by the relay's log (letta-mobile-aknkw), and ignores
        // any tools an app sends with runtime_start, so a copy here never reached a runtime. The same holds for
        // these two: they reach agents on a direct or on-device App Server, not through an Iroh host.
        fun provideAndroidExternalToolRegistry(
            runner: DeviceActionCommandRunner,
        ): ExternalToolRegistry = ExternalToolRegistry.hostTools(listOf(DeviceActionExternalTool(runner), ShellLayoutTool()))

        /**
         * One live session per stored board for the activity that asks (its canvas modules open
         * boards through it); unscoped, so each owner gets its own table and its holds die with it.
         */
        @Provides
        fun provideCanvasBoardSessions(
            store: CanvasDocumentStore,
            opLog: ca.oculair.baken.data.canvas.CanvasOpLog,
            syncTransport: ca.oculair.baken.data.canvas.CanvasSyncTransport,
        ): ca.oculair.baken.data.canvas.library.CanvasBoardSessions = ca.oculair.baken.data.canvas.library.CanvasBoardSessions(
            store,
            ca.oculair.baken.data.canvas.CanvasConversationOptions(opLog = opLog, syncTransport = syncTransport),
        )

        /**
         * Shares canvases through the Iroh host every session graph connects to (attached by
         * SessionChannelTransportFactory). Edits are queued durably in the app's files until the
         * host acknowledges them; without a host every canvas reports itself local-only.
         */
        /**
         * Where the app's canvases keep their images (and any other large things put on a board),
         * by their hash. One store for the boards and the relay, so an image placed on a board is
         * the one sent to the host, and one fetched from the host is the one the board draws.
         */
        @Provides
        @Singleton
        fun provideCanvasAssetStore(
            @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        ): ca.oculair.baken.data.storage.AssetStore =
            ca.oculair.baken.data.storage.FileAssetStore(java.io.File(context.filesDir, "canvas-assets"))

        @Provides
        @Singleton
        fun provideCanvasRelayClient(
            @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
            opLog: ca.oculair.baken.data.canvas.CanvasOpLog,
            documents: ca.oculair.baken.data.canvas.CanvasDocumentStore,
            assets: ca.oculair.baken.data.storage.AssetStore,
        ): ca.oculair.baken.data.canvas.CanvasRelayClient = documents.storedBoardsRelayClient(
            opLog = opLog,
            delivery = ca.oculair.baken.data.canvas.FileCanvasDeliveryStore(java.io.File(context.filesDir, "canvas-delivery.json")),
            assets = assets,
        )

        @Provides
        @Singleton
        @Suppress("NoDetachedCoroutineLifecycle") // Process lifetime, like the canvas op log.
        fun provideIrohCanvasRelayClient(
            relay: ca.oculair.baken.data.canvas.CanvasRelayClient,
        ): ca.oculair.baken.data.transport.iroh.IrohCanvasRelayClient =
            ca.oculair.baken.data.transport.iroh.IrohCanvasRelayClient(
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO),
                relay,
            )

        @Provides
        @Singleton
        fun provideCanvasSyncTransport(
            relay: ca.oculair.baken.data.canvas.CanvasRelayClient,
        ): ca.oculair.baken.data.canvas.CanvasSyncTransport = relay

        @Provides
        @Singleton
        fun provideCanvasPresenceTransport(
            relay: ca.oculair.baken.data.canvas.CanvasRelayClient,
        ): ca.oculair.baken.data.canvas.CanvasPresenceTransport = relay

        // letta-mobile-qfa81 (P4 row 13): approval submission routed over
        // admin_rpc when the active backend is iroh://. Injected into
        // MessageRepository.submitApproval.
        @Provides
        @Singleton
        fun provideIrohAdminRpcApprovalSource(
            transport: IChannelTransport,
            settingsRepository: ISettingsRepository,
        ): IrohAdminRpcApprovalSource = IrohAdminRpcApprovalSource(
            channelTransport = transport,
            settingsRepository = settingsRepository,
        )

        @Provides
        @Singleton
        fun provideIrohAdminRpcProjectSource(
            transport: IChannelTransport,
            settingsRepository: ISettingsRepository,
        ): IrohAdminRpcProjectSource = IrohAdminRpcProjectSource(
            channelTransport = transport,
            settingsRepository = settingsRepository,
        )

        // letta-mobile-71orq: older-message pagination (scroll up for history)
        // routes over message.list admin_rpc in iroh:// mode.
        @Provides
        @Singleton
        fun provideIrohAdminRpcTimelineTransport(
            transport: IChannelTransport,
            settingsRepository: ISettingsRepository,
        ): IrohAdminRpcTimelineTransport = IrohAdminRpcTimelineTransport(
            channelTransport = transport,
            settingsRepository = settingsRepository,
        )

        @Provides
        @Singleton
        fun provideAndroidCanonicalRuntimeFactory(
            authority: ca.oculair.baken.data.local.TimelineOwnershipAuthority,
            storage: ca.oculair.baken.data.local.TimelineOwnedStorageFactory,
            writers: ca.oculair.baken.data.session.CanonicalConversationWriters,
        ) = AndroidCanonicalTimelineRuntimeFactory(authority, storage, writers)

        @Provides
        @Singleton
        fun provideCanonicalTimelineTransport(
            remote: IrohAdminRpcTimelineTransport,
        ): ca.oculair.baken.data.timeline.TimelineTransport =
            // letta-mobile-by4vm.110.6: every conversation is read over the session channel's
            // admin_rpc (Iroh, ws://, or the on-device runtime's in-process router).
            remote

        // letta-mobile-by4vm.88: each repository below forwards to the current session graph
        // (SessionForwarding.kt), so a backend switch retargets it without a rebuild here.
        @Provides @Singleton
        fun provideAgentRepository(sessions: SessionManager): IAgentRepository = sessions.scopedAgentRepository()

        @Provides @Singleton
        fun provideAllConversationsRepository(sessions: SessionManager): IAllConversationsRepository =
            sessions.scopedAllConversationsRepository()

        @Provides @ElementsIntoSet
        fun provideSessionBackendScopedCaches(sessions: SessionManager): Set<BackendScopedCache> =
            sessions.sessionBackendScopedCaches()

        @Provides @Singleton
        fun provideConversationRepository(sessions: SessionManager): IConversationRepository =
            sessions.sessionScoped(IConversationRepository::class) { it.conversationRepository }

        @Provides @Singleton
        fun provideCronRepository(sessions: SessionManager): ICronRepository =
            sessions.sessionScoped(ICronRepository::class) { it.cronRepository }

        @Provides @Singleton
        fun provideSubagentRepository(sessions: SessionManager): ISubagentRepository =
            sessions.sessionScoped(ISubagentRepository::class) { it.subagentRepository }

        @Provides @Singleton
        fun provideSelfTodoRepository(sessions: SessionManager): ISelfTodoRepository =
            sessions.sessionScoped(ISelfTodoRepository::class) { it.selfTodoRepository }

        @Provides @Singleton
        fun provideProjectRepository(sessions: SessionManager): IProjectRepository =
            sessions.sessionScoped(IProjectRepository::class) { it.projectRepository }

        @Provides @Singleton
        fun provideToolRepository(sessions: SessionManager): IToolRepository =
            sessions.sessionScoped(IToolRepository::class) { it.toolRepository }

        // letta-mobile-by4vm.103: the session graph's memory blocks, built by the shared admin builder.
        @Provides @Singleton
        fun provideBlockRepository(sessions: SessionManager): IBlockRepository =
            sessions.sessionScoped(IBlockRepository::class) { graph ->
                graph.blockRepository as? IBlockRepository
                    ?: throw AppServerRouteUnavailable(SessionRoute.BLOCKS, "IBlockRepository")
            }

        @Provides @Singleton
        fun provideMcpServerRepository(sessions: SessionManager): IMcpServerRepository =
            sessions.sessionScoped(IMcpServerRepository::class) { it.mcpServerRepository }

        @Provides @Singleton
        fun provideModelRepository(sessions: SessionManager): IModelRepository =
            sessions.sessionScoped(IModelRepository::class) { it.modelRepository }

        @Provides @Singleton
        fun provideProviderRepository(sessions: SessionManager): IProviderRepository =
            sessions.sessionScoped(IProviderRepository::class) { it.providerRepository }

        @Provides @Singleton
        fun provideRunRepository(sessions: SessionManager): IRunRepository =
            sessions.sessionScoped(IRunRepository::class) { it.runRepository }

        @Provides @Singleton
        fun provideScheduleRepository(sessions: SessionManager): IScheduleRepository =
            sessions.sessionScoped(IScheduleRepository::class) { it.scheduleRepository }

        /** letta-mobile-ckmub.4: the backend seam; the App Server is the only backend for now. */
        @Provides
        @Singleton
        fun provideSessionRemoteSources(): ca.oculair.baken.data.session.SessionRemoteSources =
            ca.oculair.baken.data.session.SessionRemoteSources.None
    }

    @Binds
    @Singleton
    abstract fun bindSelectedChatRuntimeProvider(
        impl: ProductionSelectedChatRuntimeProvider,
    ): ca.oculair.baken.feature.chat.coordination.SelectedChatRuntimeProvider

    @Binds
    @Singleton
    abstract fun bindSettingsRepository(impl: SettingsRepository): ISettingsRepository

    @Binds
    @Singleton
    abstract fun bindChannelTransport(impl: SessionScopedChannelTransport): IChannelTransport




    @Binds
    @Singleton
    abstract fun bindSlashCommandRepository(impl: SlashCommandRepository): ISlashCommandRepository





    @Binds
    @Singleton
    abstract fun bindConversationInspectorMessageRepository(
        impl: MessageRepository,
    ): IConversationInspectorMessageRepository

    @Binds
    @Singleton
    abstract fun bindMessageRepository(impl: MessageRepository): IMessageRepository





    @Binds
    @Singleton
    abstract fun bindBugReportRepository(impl: BugReportRepository): IBugReportRepository









    @Binds
    @Singleton
    abstract fun bindChannelSyncStateStore(impl: ChannelSyncStateStore): IChannelSyncStateStore

    @Binds
    @Singleton
    abstract fun bindChannelNotificationPublisher(
        impl: ChannelNotificationPublisher,
    ): IChannelNotificationPublisher

    @Binds
    @Singleton
    abstract fun bindSystemAccessEnvironment(impl: AndroidSystemAccessEnvironment): SystemAccessEnvironment

    @Binds
    @Singleton
    abstract fun bindSystemAccessCapabilityRegistry(
        impl: DefaultSystemAccessCapabilityRegistry,
    ): SystemAccessCapabilityRegistry

    @Binds
    @Singleton
    abstract fun bindAppPrivateStorageRootProvider(
        impl: AndroidAppPrivateStorageRootProvider,
    ): AppPrivateStorageRootProvider

    @Binds
    @Singleton
    abstract fun bindSafStorageGrantStore(impl: AndroidSafStorageGrantStore): SafStorageGrantStore

    @Binds
    @Singleton
    abstract fun bindNotificationDelivery(impl: NotificationDeliveryCoordinator): NotificationDelivery

    @Binds
    @Singleton
    abstract fun bindChatClientVersionProvider(
        impl: BuildConfigChatClientVersionProvider,
    ): ChatClientVersionProvider

    @Binds
    @Singleton
    internal abstract fun bindAppStartupActions(impl: DefaultAppStartupActions): AppStartupActions
}
