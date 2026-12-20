package ca.oculair.baken.di

import android.content.Context
import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.node.control.lazyExecutionPickerSource
import ca.oculair.baken.data.node.core.AndroidCoreNodeDirs
import ca.oculair.baken.data.node.core.BakenCoreNative
import ca.oculair.baken.data.node.core.CoreNodeActivation
import ca.oculair.baken.data.node.core.CoreNodeActivationConfig
import ca.oculair.baken.data.node.core.CoreNodeSpec
import ca.oculair.baken.data.node.core.ProcessPlatformSignals
import ca.oculair.baken.data.node.core.coreNodeOptInSetting
import ca.oculair.baken.data.node.membership.lazyAgentReplicationSource
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.security.KeystoreIrohIdentityStore
import ca.oculair.baken.data.session.ProcessScope
import ca.oculair.baken.data.settings.CoreNodeSettings
import ca.oculair.baken.data.node.control.remote.PairedExecution
import ca.oculair.baken.data.session.SessionManager
import kotlinx.coroutines.flow.map
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope

/**
 * The phone's opt-in core node: a process-scoped light node (no agents, loopback only for now) with
 * this device's Iroh identity, its store under no-backup files, and the process's foreground and
 * network signals. The application follows the switch; Settings shows it. This module only binds;
 * the activation and its settings are sharedLogic's.
 */
@Module
@InstallIn(SingletonComponent::class)
object CoreNodeModule {
    private const val TAG = "BakenCoreNode"
    private const val WORKER_THREADS = 2u

    @Provides
    @Singleton
    fun provideCoreNodeActivation(
        @ApplicationContext context: Context,
        @ProcessScope scope: CoroutineScope,
    ): CoreNodeActivation {
        val spec = CoreNodeSpec(
            NodeClass.PHONE,
            BuildConfig.VERSION_NAME,
            WORKER_THREADS,
            ProcessPlatformSignals.of(context),
            packagedPatches = if (BuildConfig.EMBEDDED_LETTACODE_ASSETS_ENABLED) AndroidCoreNodeDirs.packagedPatches(context) else null,
        )
        val config = CoreNodeActivationConfig(AndroidCoreNodeDirs.lightNode(context), BakenCoreNative(spec), TAG)
        return CoreNodeActivation(scope, KeystoreIrohIdentityStore.forApp(context), config)
    }

    /** The remote session or this phone's loopback core, never both for the same picker. */
    @Provides
    @Singleton
    fun provideExecution(
        activation: Lazy<CoreNodeActivation>,
        sessions: SessionManager,
        settings: ca.oculair.baken.data.repository.SettingsRepository,
        @ProcessScope scope: CoroutineScope,
    ): PairedExecution = PairedExecution(
        scope,
        sessions.currentGraph.map { graph ->
            graph.channelTransport.takeUnless { graph.capturedConfig?.mode == ca.oculair.baken.data.model.LettaConfig.Mode.LOCAL }
        },
        lazyExecutionPickerSource({ activation.get() }, reachesPeers = false),
        lazyAgentReplicationSource { activation.get().node },
        settings.confirmedHosts,
    )

    @Provides
    fun provideExecutionPickers(execution: PairedExecution): ExecutionPickerSource = execution.pickers

    @Provides
    fun provideAgentReplication(execution: PairedExecution): AgentReplicationSource = execution.replication

    @Provides
    @Singleton
    fun provideCoreNodeSettings(
        settings: ISettingsRepository,
        activation: CoreNodeActivation,
        @ProcessScope scope: CoroutineScope,
    ): CoreNodeSettings = CoreNodeSettings(coreNodeOptInSetting(settings, scope), activation.diagnostics)
}
