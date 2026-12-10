package com.letta.mobile.startup

import android.app.Application
import android.content.Context
import com.letta.mobile.platform.push.PhoneBackgroundDelivery
import kotlinx.coroutines.CoroutineScope
import com.letta.mobile.channel.ChannelNotificationPublisher
import com.letta.mobile.data.local.LettaDatabase
import com.letta.mobile.data.node.core.CoreNodeActivation
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.CoreNodeSettings
import com.letta.mobile.debug.AutomationAuthBootstrap
import com.letta.mobile.performance.DebugPerformanceMonitor
import com.letta.mobile.performance.ProductionJankStatsMonitor
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

interface AppStartupActions {
    suspend fun ensureNotificationChannel()
    suspend fun importPendingAutomationConfig()
    suspend fun installProductionJankStats(application: Application)
    suspend fun installDebugPerformanceMonitor(application: Application)
    fun startBackgroundNotifications(scope: CoroutineScope)
    suspend fun prewarmDatabase()

    /**
     * Builds the settings repository (and, transitively, the Keystore-backed
     * EncryptedSharedPreferences behind it) off the main thread so the first
     * composition finds the singleton already constructed (letta-mobile-wyo3p).
     */
    suspend fun prewarmSettings()

    /** Follows the host's shell state until cancelled ([ISettingsRepository.followHostSettings]); runs beside the startup tasks. */
    suspend fun followHostSettings()

    /** Runs this device's opt-in core node while its Settings switch is on, until cancelled; runs beside the startup tasks. */
    suspend fun followCoreNodeOptIn()
}

@Singleton
class DefaultAppStartupActions @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val channelNotificationPublisher: ChannelNotificationPublisher,
    private val settingsRepository: Lazy<ISettingsRepository>,
    private val backgroundPush: Lazy<PhoneBackgroundDelivery>,
    private val database: Lazy<LettaDatabase>,
    private val coreNode: Lazy<CoreNodeActivation>,
    private val coreNodeSettings: Lazy<CoreNodeSettings>,
) : AppStartupActions {
    override suspend fun ensureNotificationChannel() {
        channelNotificationPublisher.ensureChannel()
    }

    override suspend fun importPendingAutomationConfig() {
        AutomationAuthBootstrap.importPendingConfig(context, settingsRepository.get())
    }

    override suspend fun installProductionJankStats(application: Application) {
        ProductionJankStatsMonitor.install(application)
    }

    override suspend fun installDebugPerformanceMonitor(application: Application) {
        DebugPerformanceMonitor.install(application)
    }

    override fun startBackgroundNotifications(scope: CoroutineScope) = backgroundPush.get().start(scope)

    override suspend fun prewarmSettings() {
        // letta-mobile-wyo3p: MasterKey + EncryptedSharedPreferences creation costs
        // ~100-200 ms (Keystore binder + Tink init). MainActivity used to build it
        // synchronously during injection; resolving it here on IO lets the Activity
        // reach first composition in parallel.
        withContext(Dispatchers.IO) {
            settingsRepository.get()
        }
    }

    override suspend fun followHostSettings() = withContext(Dispatchers.IO) { settingsRepository.get() }.followHostSettings()

    override suspend fun followCoreNodeOptIn() {
        // The switch is read through the Keystore-backed settings repository, so it is resolved on IO.
        val optIn = withContext(Dispatchers.IO) { coreNodeSettings.get().optIn.current }
        coreNode.get().followOptIn(optIn)
    }

    override suspend fun prewarmDatabase() {
        // letta-mobile-g2ff0: Room DB init is expensive (~700ms). Pre-warm it on IO
        // so the first navigation transition doesn't pay the cost synchronously.
        withContext(Dispatchers.IO) {
            database.get()
        }
    }
}
