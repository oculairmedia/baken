package ca.oculair.baken.di

import ca.oculair.baken.data.canvas.authority.remoteNotebooksOver
import ca.oculair.baken.data.canvas.workspace.SharedNotebooks
import ca.oculair.baken.data.model.RecentModelsStore
import ca.oculair.baken.data.model.SettingsStoreRecentModels
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ConversationModelRepository
import ca.oculair.baken.data.repository.modelcontrol.ModelCatalogRepository
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectionRepository
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * letta-mobile-w4q4p: App Server provider/model control over the session's
 * channel transport (Iroh admin_rpc). The repositories live in sharedLogic;
 * this module only binds them.
 */
@Module
@InstallIn(SingletonComponent::class)
object ModelControlModule {
    @Provides
    @Singleton
    fun provideModelControlRpc(transport: IChannelTransport): AdminRpcInvoker =
        AdminRpcInvoker.overTransport { transport }

    /** letta-mobile-ckmub.2: the shell's Providers page and the chat's picker share one catalog. */
    @Provides
    @Singleton
    fun provideModelControlSession(transport: IChannelTransport): ModelControlSession =
        ca.oculair.baken.data.repository.modelcontrol.modelControlSession({ transport })

    /** n2stx.2.2: notes the host shares with this device; the RPC resolves on the first call, not at composition. */
    @Provides
    @Singleton
    fun provideSharedNotebooks(rpc: Lazy<AdminRpcInvoker>): SharedNotebooks = remoteNotebooksOver { rpc.get() }

    @Provides
    @Singleton
    fun provideProviderConnectionRepository(session: ModelControlSession): ProviderConnectionRepository = session.providers

    @Provides
    @Singleton
    fun provideModelCatalogRepository(session: ModelControlSession): ModelCatalogRepository = session.catalog

    @Provides
    @Singleton
    fun provideConversationModelRepository(
        rpc: AdminRpcInvoker,
        recents: RecentModelsStore,
    ): ConversationModelRepository = ConversationModelRepository(rpc, recents = recents)

    /** letta-mobile-bzvro.18: the picker's "Recent" group, kept in the app's settings store. */
    @Provides
    @Singleton
    fun provideRecentModelsStore(store: SecureSettingsStore): RecentModelsStore =
        RecentModelsStore(SettingsStoreRecentModels(store))
}
