package ca.oculair.baken.di

import android.content.Context
import ca.oculair.baken.data.canvas.CanvasRelayClient
import ca.oculair.baken.data.plugin.catalog.liveViewsSetting
import ca.oculair.baken.data.plugin.remote.PluginHostConnection
import ca.oculair.baken.data.plugin.remote.hostPluginViewsModel
import ca.oculair.baken.data.plugin.remote.pluginAdminLinkOver
import ca.oculair.baken.data.plugin.view.PluginViewsModel
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

/**
 * letta-mobile-cdgpr.8: the shared plugin views model over the session's channel transport (Iroh
 * admin_rpc), with packages uploaded through the canvas relay. The "Live plugin views" switch is
 * persisted in this device's DataStore preferences. This module only binds; the model is sharedLogic's.
 */
@Module
@InstallIn(SingletonComponent::class)
object PluginViewsModule {
    @Provides
    @Singleton
    @Suppress("NoDetachedCoroutineLifecycle") // Process lifetime, like the canvas relay it uploads through.
    fun providePluginViewsModel(
        transport: IChannelTransport,
        relay: CanvasRelayClient,
        settings: ISettingsRepository,
    ): PluginViewsModel {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return hostPluginViewsModel(
            host = PluginHostConnection.onEachChange(pluginAdminLinkOver { transport }, transport.state),
            relay = relay,
            liveViews = liveViewsSetting(settings, scope),
            scope = scope,
        )
    }
}

/** The app's [PluginViewsModel] for nav-graph composables, which have no view model of their own. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PluginViewsEntryPoint {
    fun pluginViews(): PluginViewsModel
}

fun pluginViewsOf(context: Context): PluginViewsModel =
    EntryPointAccessors.fromApplication(context.applicationContext, PluginViewsEntryPoint::class.java).pluginViews()
