package com.letta.mobile.di

import android.content.Context
import ca.oculair.meridian.BuildConfig
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.data.node.control.ExecutionPickerSource
import com.letta.mobile.data.node.control.lazyExecutionPickerSource
import com.letta.mobile.data.node.core.AndroidCoreNodeDirs
import com.letta.mobile.data.node.core.BakenCoreNative
import com.letta.mobile.data.node.core.CoreNodeActivation
import com.letta.mobile.data.node.core.CoreNodeActivationConfig
import com.letta.mobile.data.node.core.CoreNodeSpec
import com.letta.mobile.data.node.core.ProcessPlatformSignals
import com.letta.mobile.data.node.core.coreNodeOptInSetting
import com.letta.mobile.data.node.membership.lazyAgentReplicationSource
import com.letta.mobile.data.node.placement.AgentReplicationSource
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.security.KeystoreIrohIdentityStore
import com.letta.mobile.data.session.ProcessScope
import com.letta.mobile.data.settings.CoreNodeSettings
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

    /**
     * Where the shell reads where an agent runs: the phone's core node, built only once something first reads it. It
     * is a loopback light node, so it reads placement but starts no move to another device.
     */
    @Provides
    @Singleton
    fun provideExecutionPickers(activation: Lazy<CoreNodeActivation>): ExecutionPickerSource =
        lazyExecutionPickerSource({ activation.get() }, reachesPeers = false)

    /**
     * Where the shell reads where an agent runs and whether the phone's copy is current (replication-v1), over the same
     * core node, built only once something first reads it.
     */
    @Provides
    @Singleton
    fun provideAgentReplication(activation: Lazy<CoreNodeActivation>): AgentReplicationSource =
        lazyAgentReplicationSource { activation.get().node }

    @Provides
    @Singleton
    fun provideCoreNodeSettings(
        settings: ISettingsRepository,
        activation: CoreNodeActivation,
        @ProcessScope scope: CoroutineScope,
    ): CoreNodeSettings = CoreNodeSettings(coreNodeOptInSetting(settings, scope), activation.diagnostics)
}
