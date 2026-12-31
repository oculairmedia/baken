package ca.oculair.baken.di

import ca.oculair.baken.data.local.LettaDatabase
import ca.oculair.baken.runtime.local.EmbeddedLettaCodeModelSelection
import ca.oculair.baken.data.pairing.journey.provision.FirstModelLaunch
import ca.oculair.baken.data.local.RoomRuntimeEventOutbox
import ca.oculair.baken.runtime.local.AndroidNetworkBridge
import ca.oculair.baken.runtime.local.BuildConfigEmbeddedLettaCodeRuntimeStatusProvider
import ca.oculair.baken.runtime.local.EmbeddedLettaCodeRuntimeStatusProvider
import ca.oculair.baken.runtime.local.LiteRtLmOnDeviceChatCompletionEngine
import ca.oculair.baken.runtime.local.LocalAndroidNetworkBridge
import ca.oculair.baken.runtime.local.CatalogOnDeviceModelCapabilities
import ca.oculair.baken.runtime.local.LocalOpenAiOnDeviceBridge
import ca.oculair.baken.runtime.local.NativeLettaCodeNodeBridge
import ca.oculair.baken.runtime.local.AndroidLocalAppServerLaunchSource
import ca.oculair.baken.runtime.local.EmbeddedNode
import ca.oculair.baken.runtime.local.LibnodeAppServerLauncher
import ca.oculair.baken.runtime.local.androidLocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.transport.appserver.AppServerDiscovery
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import ca.oculair.baken.data.session.LocalRuntimeDialer
import ca.oculair.baken.data.session.ProcessScope
import ca.oculair.baken.runtime.local.AndroidLocalRuntimeDialer
import kotlinx.coroutines.CoroutineScope
import ca.oculair.baken.runtime.local.OnDeviceChatCompletionEngine
import ca.oculair.baken.runtime.local.OnDeviceModelImporter
import ca.oculair.baken.runtime.local.OnDeviceModelCapabilities
import ca.oculair.baken.runtime.local.OnDeviceOpenAiBridge
import ca.oculair.baken.runtime.local.SafOnDeviceModelImporter
import ca.oculair.baken.runtime.clipboard.AndroidClipboardProvider
import ca.oculair.baken.runtime.clipboard.ClipboardProvider
import ca.oculair.baken.runtime.clipboard.ClipboardTool
import ca.oculair.baken.runtime.hardware.AndroidDeviceHardwareControlProvider
import ca.oculair.baken.runtime.hardware.DeviceHardwareControlProvider
import ca.oculair.baken.runtime.hardware.DeviceHardwareControlTool
import ca.oculair.baken.runtime.local.modelcatalog.AssetEmbeddedModelRepository
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelRepository
import ca.oculair.baken.runtime.RuntimeEventOutbox
import ca.oculair.baken.runtime.actions.AndroidMobileActionCapabilityProvider
import ca.oculair.baken.runtime.actions.InMemoryMobileActionAuditSink
import ca.oculair.baken.runtime.actions.MobileActionAuditSink
import ca.oculair.baken.runtime.actions.MobileActionCapabilityProvider
import ca.oculair.baken.runtime.actions.MobileExternalToolHandler
import ca.oculair.baken.runtime.screen.AndroidScreenCaptureProvider
import ca.oculair.baken.runtime.screen.ScreenCaptureProvider
import ca.oculair.baken.runtime.screen.ScreenCaptureTool
import ca.oculair.baken.runtime.sensors.AndroidDeviceSensorSampler
import ca.oculair.baken.runtime.sensors.AndroidDeviceSensorSnapshotProvider
import ca.oculair.baken.runtime.sensors.DeviceSensorReadTool
import ca.oculair.baken.runtime.sensors.DeviceSensorSampler
import ca.oculair.baken.runtime.sensors.DeviceSensorSnapshotProvider
import android.app.Application
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.multibindings.ElementsIntoSet
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object RuntimeModule {
    @Provides
    fun firstModelLaunch(source: AndroidLocalAppServerLaunchSource) = FirstModelLaunch { config ->
        source.prepareModel(config) to config?.let { EmbeddedLettaCodeModelSelection.from(it)?.lettaCodeModelHandle }
    }

    @Provides
    @Singleton
    fun provideRuntimeEventOutbox(database: LettaDatabase): RuntimeEventOutbox =
        RoomRuntimeEventOutbox(database)

    @Provides
    @Singleton
    fun provideDeviceSensorSnapshotProvider(
        @ApplicationContext context: Context,
    ): DeviceSensorSnapshotProvider = AndroidDeviceSensorSnapshotProvider(context)

    @Provides
    @Singleton
    fun provideDeviceHardwareControlProvider(
        @ApplicationContext context: Context,
    ): DeviceHardwareControlProvider = AndroidDeviceHardwareControlProvider(context)

    @Provides
    @Singleton
    fun provideClipboardProvider(
        @ApplicationContext context: Context,
    ): ClipboardProvider = AndroidClipboardProvider(context)

    @Provides
    @Singleton
    fun provideDeviceSensorSampler(sampler: AndroidDeviceSensorSampler): DeviceSensorSampler = sampler

    @Provides
    @Singleton
    fun provideScreenCaptureProvider(application: Application): ScreenCaptureProvider =
        AndroidScreenCaptureProvider(application)

    @Provides
    @Singleton
    fun provideDeviceSensorReadTool(
        provider: DeviceSensorSnapshotProvider,
        sampler: DeviceSensorSampler,
    ): DeviceSensorReadTool = DeviceSensorReadTool(provider, sampler)

    @Provides
    @Singleton
    fun provideDeviceHardwareControlTool(provider: DeviceHardwareControlProvider): DeviceHardwareControlTool =
        DeviceHardwareControlTool(provider)

    @Provides
    @Singleton
    fun provideEmbeddedNode(bridge: NativeLettaCodeNodeBridge): EmbeddedNode = bridge

    @Provides
    @Singleton
    fun provideLocalAppServerLauncher(launcher: LibnodeAppServerLauncher): LocalAppServerLauncher = launcher

    /**
     * letta-mobile-by4vm.110.5: the on-device App Server host. Lazy: building it starts nothing;
     * the first `acquire()` (the first LOCAL_RUNTIME dial, by4vm.110.6) launches node.
     */
    @Provides
    @Singleton
    fun provideLocalAppServerHost(
        launcher: LocalAppServerLauncher,
        launchSource: AndroidLocalAppServerLaunchSource,
        @ProcessScope scope: CoroutineScope,
    ): LocalAppServerHost = androidLocalAppServerHost(
        launcher = launcher,
        launchSource = launchSource,
        discovery = AppServerDiscovery(HttpClient(OkHttp)),
        scope = scope,
    )

    /** letta-mobile-by4vm.110.6: how a LOCAL_RUNTIME session's channel dials the host above. */
    @Provides
    @Singleton
    fun provideLocalRuntimeDialer(dialer: AndroidLocalRuntimeDialer): LocalRuntimeDialer = dialer

    @Provides
    @Singleton
    fun provideOnDeviceOpenAiBridge(bridge: LocalOpenAiOnDeviceBridge): OnDeviceOpenAiBridge = bridge

    @Provides
    @Singleton
    fun provideAndroidNetworkBridge(bridge: LocalAndroidNetworkBridge): AndroidNetworkBridge = bridge

    @Provides
    @Singleton
    fun provideMobileActionAuditSink(): MobileActionAuditSink = InMemoryMobileActionAuditSink()

    @Provides
    @Singleton
    fun provideNotificationStore(): ca.oculair.baken.runtime.notifications.NotificationStore =
        ca.oculair.baken.runtime.notifications.InMemoryNotificationStore()

    @Provides
    @IntoSet
    @Singleton
    fun provideNotificationPollTool(
        @ApplicationContext context: Context,
        store: ca.oculair.baken.runtime.notifications.NotificationStore,
    ): MobileExternalToolHandler = ca.oculair.baken.runtime.notifications.NotificationPollTool(
        store = store,
        isAccessGranted = {
            ca.oculair.baken.runtime.notifications.LettaNotificationListenerService
                .isNotificationAccessGranted(context)
        },
    )

    @Provides
    @IntoSet
    @Singleton
    fun provideAndroidMobileActionCapabilityProvider(
        @ApplicationContext context: Context,
    ): MobileActionCapabilityProvider = AndroidMobileActionCapabilityProvider(context)

    @Provides
    @IntoSet
    @Singleton
    fun provideScreenCaptureTool(provider: ScreenCaptureProvider): MobileExternalToolHandler =
        ScreenCaptureTool(provider)

    @Provides
    @IntoSet
    @Singleton
    fun provideClipboardTool(tool: ClipboardTool): MobileExternalToolHandler = tool

    @Provides
    @ElementsIntoSet
    @Singleton
    fun provideMobileExternalToolHandlers(): Set<MobileExternalToolHandler> = emptySet()

    @Provides
    @Singleton
    fun provideOnDeviceModelCapabilities(
        capabilities: CatalogOnDeviceModelCapabilities,
    ): OnDeviceModelCapabilities = capabilities

    @Provides
    @Singleton
    fun provideOnDeviceChatCompletionEngine(
        engine: LiteRtLmOnDeviceChatCompletionEngine,
    ): OnDeviceChatCompletionEngine = engine

    @Provides
    @Singleton
    fun provideOnDeviceModelImporter(importer: SafOnDeviceModelImporter): OnDeviceModelImporter = importer

    @Provides
    @Singleton
    fun provideEmbeddedLettaCodeRuntimeStatusProvider(
        provider: BuildConfigEmbeddedLettaCodeRuntimeStatusProvider,
    ): EmbeddedLettaCodeRuntimeStatusProvider = provider

    @Provides
    @Singleton
    fun provideEmbeddedModelRepository(repository: AssetEmbeddedModelRepository): EmbeddedModelRepository = repository
}
