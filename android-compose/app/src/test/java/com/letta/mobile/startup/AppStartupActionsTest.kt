package com.letta.mobile.startup

import android.app.Application
import android.content.Context
import com.letta.mobile.platform.push.PhoneBackgroundDelivery
import com.letta.mobile.channel.ChannelNotificationPublisher
import com.letta.mobile.data.local.LettaDatabase
import com.letta.mobile.data.node.core.CoreNodeActivation
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.CoreNodeSettings
import com.letta.mobile.data.settings.SettingValue
import com.letta.mobile.debug.AutomationAuthBootstrap
import com.letta.mobile.performance.DebugPerformanceMonitor
import com.letta.mobile.performance.ProductionJankStatsMonitor
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class AppStartupActionsTest {
    private val context: Context = mockk()
    private val channelNotificationPublisher: ChannelNotificationPublisher = mockk(relaxed = true)
    private val settingsRepository: ISettingsRepository = mockk()
    private val lazySettingsRepository: Lazy<ISettingsRepository> = mockk()
    private val backgroundPush: PhoneBackgroundDelivery = mockk(relaxed = true)
    private val application: Application = mockk()
    private val database: Lazy<LettaDatabase> = mockk()
    private val coreNode: CoreNodeActivation = mockk()
    private val coreNodeSwitch = MutableStateFlow(false)

    private lateinit var startupActions: DefaultAppStartupActions

    @Before
    fun setUp() {
        every { lazySettingsRepository.get() } returns settingsRepository
        every { database.get() } returns mockk()
        mockkObject(AutomationAuthBootstrap)
        mockkObject(ProductionJankStatsMonitor)
        mockkObject(DebugPerformanceMonitor)

        startupActions = DefaultAppStartupActions(
            context = context,
            channelNotificationPublisher = channelNotificationPublisher,
            settingsRepository = lazySettingsRepository,
            backgroundPush = Lazy { backgroundPush },
            database = database,
            coreNode = Lazy { coreNode },
            coreNodeSettings = Lazy { CoreNodeSettings(SettingValue(coreNodeSwitch) { coreNodeSwitch.value = it }, emptyFlow()) },
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `ensureNotificationChannel calls channelNotificationPublisher`() = runTest {
        startupActions.ensureNotificationChannel()

        verify { channelNotificationPublisher.ensureChannel() }
    }

    @Test
    fun `importPendingAutomationConfig calls AutomationAuthBootstrap`() = runTest {
        every { AutomationAuthBootstrap.importPendingConfig(any(), any<ISettingsRepository>()) } returns Unit

        startupActions.importPendingAutomationConfig()

        verify { AutomationAuthBootstrap.importPendingConfig(context, settingsRepository) }
    }

    @Test
    fun `installProductionJankStats calls ProductionJankStatsMonitor`() = runTest {
        every { ProductionJankStatsMonitor.install(any()) } returns Unit

        startupActions.installProductionJankStats(application)

        verify { ProductionJankStatsMonitor.install(application) }
    }

    @Test
    fun `installDebugPerformanceMonitor calls DebugPerformanceMonitor`() = runTest {
        every { DebugPerformanceMonitor.install(any()) } returns Unit

        startupActions.installDebugPerformanceMonitor(application)

        verify { DebugPerformanceMonitor.install(application) }
    }

    @Test
    fun `prewarmSettings resolves the settings repository`() = runTest {
        startupActions.prewarmSettings()

        verify(exactly = 1) { lazySettingsRepository.get() }
    }

    @Test
    fun `followHostSettings follows the host through the settings repository`() = runTest {
        var follows = 0
        coEvery { settingsRepository.followHostSettings() } coAnswers { follows += 1 }

        startupActions.followHostSettings()

        assertEquals(1, follows)
        coVerify(exactly = 1) { settingsRepository.followHostSettings() }
    }

    @Test
    fun `followCoreNodeOptIn runs the core node from the Settings switch`() = runTest {
        val followed = slot<Flow<Boolean>>()
        coEvery { coreNode.followOptIn(capture(followed)) } returns Unit

        startupActions.followCoreNodeOptIn()

        assertSame(coreNodeSwitch, followed.captured)
    }

    @Test
    fun `background notifications use the process scope`() = runTest {
        startupActions.startBackgroundNotifications(backgroundScope)

        verify { backgroundPush.start(backgroundScope) }
    }
}
