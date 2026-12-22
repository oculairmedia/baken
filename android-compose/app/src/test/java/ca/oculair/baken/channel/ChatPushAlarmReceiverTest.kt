package ca.oculair.baken.channel

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import ca.oculair.baken.data.push.PushTransport
import ca.oculair.baken.data.push.PushTransportStartup
import ca.oculair.baken.data.clientstore.BackgroundPushPreferences
import ca.oculair.baken.data.push.PushTransportStatus
import ca.oculair.baken.data.push.policy.BackgroundPushPreference
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnRuntimeEvent
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.ActiveTurnTerminalKind
import ca.oculair.baken.data.session.SessionGraph
import ca.oculair.baken.data.session.SessionManager
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.platform.push.backgroundPushController
import dagger.hilt.android.components.ServiceComponent
import dagger.hilt.android.internal.builders.ServiceComponentBuilder
import dagger.hilt.android.internal.managers.ServiceComponentManager
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowService
import java.util.concurrent.CompletableFuture

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    application = PushLifecycleTestApplication::class,
    shadows = [PushServiceShadow::class],
)
class ChatPushAlarmReceiverTest {
    private val process get() = RuntimeEnvironment.getApplication() as PushLifecycleTestApplication
    private val platform get() = process.platform
    private var controller: ServiceController<ChatPushService>? = null
    private val context = mockk<Context>()
    private val alarmManager = mockk<AlarmManager>(relaxed = true)
    private val alarmIntent = mockk<PendingIntent>(relaxed = true)
    private val graph = mockk<SessionGraph>()
    private val graphs = MutableStateFlow(graph)
    private val sessions = mockk<SessionManager>()

    @Before
    fun bindAndroidServices() {
        every { sessions.currentGraph } returns graphs
        every { graph.activeTurns } returns null
        val notifications = mockk<NotificationManager>()
        every { notifications.areNotificationsEnabled() } returns true
        every { context.applicationContext } returns context
        every { context.packageName } returns "ca.oculair.baken"
        every { context.getSystemService(Context.ALARM_SERVICE) } returns alarmManager
        every { context.getSystemService(Context.NOTIFICATION_SERVICE) } returns notifications

        mockkStatic(PendingIntent::class)
        every { PendingIntent.getBroadcast(context, any(), any(), any()) } returns alarmIntent

        mockkStatic(ContextCompat::class)
        every {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
        } returns PackageManager.PERMISSION_GRANTED
        every { ContextCompat.startForegroundService(context, any()) } answers { platform.acceptStart() }
        every { context.stopService(any()) } answers {
            platform.stopUnconditionally()
            false
        }

        mockkStatic(Context::backgroundPushController)
    }

    @After
    fun releaseAndroidServices() {
        controller?.destroy()
        unmockkStatic(Context::backgroundPushController)
        unmockkStatic(ContextCompat::class)
        unmockkStatic(PendingIntent::class)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun registeredPushProtectsOnlyTheLiveLocalTurnWithoutSchedulingRecovery() = runTest {
        val turns = ActiveTurnSession(backgroundScope)
        val conversation = ConversationId("conv-local")
        val turn = ActiveTurnIdentity("run-local", "turn-local")
        every { graph.activeTurns } returns turns
        every { graph.channelTransport.hasActiveChatTurn(conversation.value) } returns true
        val delivery = bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Active("ntfy", false))
        delivery.start(backgroundScope)
        runCurrent()
        delivery.reconcile(activityResumed = true)
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any()) }

        turns.start(conversation, AgentId("agent-local"), turn)
        runCurrent()
        assertTrue(delivery.needsService())
        assertFalse(delivery.needsFallback())
        delivery.reconcile(activityResumed = true)
        verify(atLeast = 1) { ContextCompat.startForegroundService(context, any()) }
        verify(exactly = 0) { alarmManager.setAndAllowWhileIdle(any(), any(), any()) }

        createService(delivery)
        assertEquals(Service.START_NOT_STICKY, deliverStart(platform.latestStart))
        turns.terminate(conversation, turn, ActiveTurnTerminalKind.Finished)
        runCurrent()
        drainMain()

        assertFalse(delivery.needsService())
        assertEquals(listOf(platform.latestStart), platform.stopped)
        verify(exactly = 0) { context.stopService(any()) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun existingIdleTimeoutTerminalReleasesLiveServiceWithoutAnotherTimer() = runTest {
        val turns = ActiveTurnSession(backgroundScope)
        val conversation = ConversationId("conv-timeout")
        every { graph.activeTurns } returns turns
        every { graph.channelTransport.hasActiveChatTurn(conversation.value) } returns true
        val delivery = bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Active("ntfy", false))
        delivery.start(backgroundScope)
        fun lifecycle(status: RuntimeRunStatus, reason: String? = null) = turns.onEvent(
            ActiveTurnRuntimeEvent(
                conversation, AgentId("agent"), RuntimeEventPayload.RunLifecycleChanged(status, reason = reason), RunId("local"),
            ),
        )
        lifecycle(RuntimeRunStatus.Started)
        runCurrent()
        assertTrue(delivery.needsService())
        delivery.reconcile(activityResumed = true)
        verify(atLeast = 1) { ContextCompat.startForegroundService(context, any()) }
        createService(delivery)
        assertEquals(Service.START_NOT_STICKY, deliverStart(platform.latestStart))
        lifecycle(RuntimeRunStatus.Failed, "App Server turn idle for 300000ms (no terminal stop_reason)")
        runCurrent()
        drainMain()

        assertFalse(delivery.needsService())
        assertEquals(listOf(platform.latestStart), platform.stopped)
        verify(exactly = 0) { context.stopService(any()) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun disabledOrHostOnlyTurnsNeverStartTheService() = runTest {
        val turns = ActiveTurnSession(backgroundScope)
        val conversation = ConversationId("conv-other")
        every { graph.activeTurns } returns turns
        every { graph.channelTransport.hasActiveChatTurn(conversation.value) } returns false
        val delivery = bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Active("ntfy", false))
        delivery.start(backgroundScope)
        turns.start(conversation, AgentId("agent"), ActiveTurnIdentity("run", "turn"))
        runCurrent()
        delivery.reconcile(activityResumed = true)
        delivery.select(BackgroundPushPreference.Disabled)
        every { graph.channelTransport.hasActiveChatTurn("local") } returns true
        turns.start(ConversationId("local"), AgentId("agent"), ActiveTurnIdentity("r2", "t2"))
        runCurrent()
        delivery.reconcile(activityResumed = true)
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any()) }
    }

    @Test
    fun automaticDeliveryWithAnActiveSubscriptionCancelsTheAlarmWithoutStartingFallback() {
        bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Active("Distributor", isEmbeddedFcm = false))

        fireRecoveryAlarm()

        verifyFallbackCancelled()
    }

    @Test
    fun unresolvedAutomaticDeliverySkipsAQueuedAlarmAndHeartbeat() = runTest {
        val transport = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Resolving)
        val delivery = bindDelivery(BackgroundPushPreference.Auto, transport)
        val worker = ChannelHeartbeatWorker(context, mockk<WorkerParameters>(relaxed = true))

        fireRecoveryAlarm()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        verifyFallbackCancelled()

        transport.value = PushTransportStatus.Active("Distributor", isEmbeddedFcm = false)
        delivery.reconcile(activityResumed = true)

        verify(exactly = 0) { alarmManager.setAndAllowWhileIdle(any(), any(), any()) }
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any()) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun automaticFallbackStartsOnlyAfterStartupFindsNoRegistration() = runTest {
        val status = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Resolving)
        val heartbeat = mockk<ChannelHeartbeatScheduler>(relaxed = true)
        val delivery = bindDelivery(BackgroundPushPreference.Auto, status, heartbeat)

        delivery.reconcile(activityResumed = true)
        delivery.start(backgroundScope)
        runCurrent()

        verify(exactly = 0) { heartbeat.schedule() }
        verify(exactly = 0) { alarmManager.setAndAllowWhileIdle(any(), any(), any()) }
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any()) }

        status.value = PushTransportStatus.Unconfigured
        runCurrent()

        verify(exactly = 1) { heartbeat.schedule() }
        verify(exactly = 1) { alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, any(), alarmIntent) }
    }

    @Test
    fun disabledDeliveryCancelsTheAlarmEvenWithoutARegisteredSubscription() {
        bindDelivery(BackgroundPushPreference.Disabled, PushTransportStatus.Unconfigured)

        fireRecoveryAlarm()

        verifyFallbackCancelled()
    }

    @Test
    fun automaticDeliveryWithoutARegistrationStillSchedulesAndStartsFallback() {
        bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Unconfigured)

        fireRecoveryAlarm()

        verify(exactly = 1) { alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, any(), alarmIntent) }
        verify(exactly = 1) {
            ContextCompat.startForegroundService(context, match { it.component?.className == ChatPushService::class.java.name })
        }
        verify(exactly = 0) { alarmManager.cancel(any<PendingIntent>()) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun initialRegistrationWaitsForTheLatestSavedPolicyButStillStartsWhenDisabled() = runTest {
        val settings = BackgroundPushPreferences(InMemorySecureSettingsStore()).apply {
            set(BackgroundPushPreference.Auto)
        }
        val transport = mockk<PushTransport>()
        val releaseInitialPolicy = CompletableDeferred<Unit>()
        val effects = mutableListOf<String>()
        every { transport.status } returns MutableStateFlow(PushTransportStatus.Active("Distributor", false))
        coEvery { transport.setEnabled(true) } coAnswers {
            effects += "enable"
            releaseInitialPolicy.await()
        }
        coEvery { transport.setEnabled(false) } coAnswers { effects += "disable"; Unit }
        val delivery = AndroidBackgroundPush(
            context, transport, settings, mockk(relaxed = true), mockk(relaxed = true),
            PushTransportStartup { effects += "start" },
            { sessions },
        )

        delivery.start(backgroundScope)
        runCurrent()
        assertEquals(listOf("enable"), effects)
        delivery.select(BackgroundPushPreference.Disabled)
        releaseInitialPolicy.complete(Unit)
        runCurrent()

        assertEquals(listOf("enable", "disable", "start"), effects)
        delivery.start(backgroundScope)
        runCurrent()
        assertEquals(1, effects.count { it == "start" })
    }

    @Test
    fun clearedDemandPromotesAcceptedAppStartBeforeStopping() {
        val delivery = startPersistentFallback()
        delivery.select(BackgroundPushPreference.Disabled)
        createService(delivery)

        assertEquals(Service.START_NOT_STICKY, deliverStart(1))
        assertEquals(listOf("promote:1", "stop:1"), platform.calls)
    }

    @Test
    fun clearedDemandPromotesAcceptedAlarmStartBeforeStopping() {
        val status = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Unconfigured)
        val delivery = bindDelivery(BackgroundPushPreference.Auto, status)
        fireRecoveryAlarm()
        // Change the source before the reconciliation coroutine can observe it.
        status.value = PushTransportStatus.Active("Distributor", false)
        createService(delivery)

        assertEquals(Service.START_NOT_STICKY, deliverStart(1))
        assertEquals(listOf("promote:1", "stop:1"), platform.calls)
    }

    @Test
    fun demandClearedBetweenCreationAndStartDeliveryStillPromotesBeforeStopping() {
        val status = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Unconfigured)
        val delivery = bindDelivery(BackgroundPushPreference.Auto, status)
        fireRecoveryAlarm()
        createService(delivery)
        status.value = PushTransportStatus.Active("Distributor", false)

        assertEquals(Service.START_NOT_STICKY, deliverStart(1))
        assertEquals(listOf("promote:1", "stop:1"), platform.calls)
    }

    @Test
    fun renewedDemandBeforeStartDeliveryKeepsPersistentFallbackSticky() {
        val delivery = startPersistentFallback()
        delivery.select(BackgroundPushPreference.Disabled)
        delivery.select(BackgroundPushPreference.Auto)
        delivery.reconcile(activityResumed = true)
        createService(delivery)

        assertEquals(Service.START_STICKY, deliverStart(1))
        assertEquals(Service.START_STICKY, deliverStart(platform.latestStart))
        assertTrue(platform.stopped.isEmpty())
        assertFalse(platform.calls.contains("external-stop"))
    }

    @Test
    fun queuedIdleSignalDoesNotStopAnAlreadyPromotedServiceAfterDemandReturns() {
        val status = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Unconfigured)
        val delivery = bindDelivery(BackgroundPushPreference.Auto, status)
        delivery.reconcile(activityResumed = true)
        createService(delivery)
        assertEquals(Service.START_STICKY, deliverStart(1))
        drainMain()

        CompletableFuture.runAsync {
            status.value = PushTransportStatus.Active("Distributor", false)
            delivery.reconcile()
            status.value = PushTransportStatus.Unconfigured
        }.join()
        drainMain()

        assertEquals(1, platform.latestStart)
        assertTrue(platform.stopped.isEmpty())
        assertFalse(platform.calls.contains("external-stop"))

        // A second idle signal must still be delivered when its preceding true/false
        // transitions both finish before the main looper runs (an idle Boolean would conflate).
        CompletableFuture.runAsync {
            delivery.reconcile()
            status.value = PushTransportStatus.Active("Distributor", false)
            delivery.reconcile()
        }.join()
        drainMain()

        assertEquals(listOf(1), platform.stopped)
    }

    @Test
    fun idleStopCannotTearDownANewerUndeliveredStart() {
        val delivery = startPersistentFallback()
        createService(delivery)
        assertEquals(Service.START_STICKY, deliverStart(1))
        drainMain()
        fireRecoveryAlarm()
        delivery.reconcile(activityResumed = true)
        delivery.select(BackgroundPushPreference.Disabled)
        drainMain()

        assertEquals(listOf("promote:1", "stale:1"), platform.calls)
        assertEquals(Service.START_NOT_STICKY, deliverStart(2))
        assertEquals(Service.START_NOT_STICKY, deliverStart(3))
        assertEquals(listOf("promote:1", "stale:1", "promote:2", "stale:2", "promote:3", "stop:3"), platform.calls)
    }

    @Test
    fun refusedAlarmLaunchLeavesRecoveryScheduled() {
        bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Unconfigured)
        every { ContextCompat.startForegroundService(context, any()) } throws IllegalStateException("BG start refused")

        fireRecoveryAlarm()

        assertEquals(0, platform.latestStart)
        verify(exactly = 1) { alarmManager.setAndAllowWhileIdle(any(), any(), alarmIntent) }
        verify(exactly = 0) { alarmManager.cancel(any<PendingIntent>()) }
    }

    @Test
    fun promotionRefusalDoesNotLeaveAStickyUnpromotedService() {
        val delivery = bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Unconfigured)
        fireRecoveryAlarm()
        platform.refusePromotion = true
        createService(delivery)

        assertEquals(Service.START_NOT_STICKY, deliverStart(1))
        assertEquals(listOf("refused:1", "stop:1"), platform.calls)
        verify(exactly = 0) { alarmManager.cancel(any<PendingIntent>()) }
    }

    private fun startPersistentFallback() =
        bindDelivery(BackgroundPushPreference.Auto, PushTransportStatus.Unconfigured).also {
            it.reconcile(activityResumed = true)
        }

    private fun createService(delivery: AndroidBackgroundPush) {
        process.dependencies = ChatPushServiceDependencies(mockk(relaxed = true), delivery)
        controller = Robolectric.buildService(ChatPushService::class.java).create()
    }

    private fun deliverStart(startId: Int): Int {
        platform.delivering = startId
        return checkNotNull(controller).get().onStartCommand(Intent(), 0, startId)
    }

    private fun drainMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun bindDelivery(mode: BackgroundPushPreference, status: PushTransportStatus) =
        bindDelivery(mode, MutableStateFlow(status))

    private fun bindDelivery(
        mode: BackgroundPushPreference,
        status: MutableStateFlow<PushTransportStatus>,
        heartbeat: ChannelHeartbeatScheduler = mockk(relaxed = true),
    ): AndroidBackgroundPush {
        val settings = BackgroundPushPreferences(InMemorySecureSettingsStore()).apply { set(mode) }
        val transport = mockk<PushTransport>()
        every { transport.status } returns status
        coEvery { transport.setEnabled(any()) } returns Unit
        val delivery = AndroidBackgroundPush(
            context, transport, settings, heartbeat, mockk(relaxed = true), PushTransportStartup { }, { sessions },
        )
        every { context.backgroundPushController() } returns delivery
        return delivery
    }

    private fun fireRecoveryAlarm() {
        ChatPushAlarmReceiver().onReceive(context, Intent(ChatPushAlarmScheduler.ACTION_RECOVER_CHAT_PUSH))
    }

    private fun verifyFallbackCancelled() {
        verify(exactly = 1) { alarmManager.cancel(alarmIntent) }
        verify(exactly = 1) { alarmIntent.cancel() }
        verify(exactly = 0) { alarmManager.setAndAllowWhileIdle(any(), any(), any()) }
        verify(exactly = 0) { ContextCompat.startForegroundService(context, any()) }
    }
}

class PushLifecycleTestApplication : Application(),
    GeneratedComponentManager<ServiceComponentManager.ServiceComponentBuilderEntryPoint> {
    lateinit var dependencies: ChatPushServiceDependencies
    internal val platform = PushServicePlatform()

    override fun generatedComponent(): ServiceComponentManager.ServiceComponentBuilderEntryPoint =
        object : GeneratedComponent, ServiceComponentManager.ServiceComponentBuilderEntryPoint {
            override fun serviceComponentBuilder() = serviceBuilder()
        }

    private fun serviceBuilder(): ServiceComponentBuilder = object : ServiceComponentBuilder {
        override fun service(service: Service) = this
        override fun build(): ServiceComponent = object : GeneratedComponent, ServiceComponent, ChatPushService_GeneratedInjector {
            override fun injectChatPushService(service: ChatPushService) {
                service.deps = dependencies
            }
        }
    }
}

@Implements(Service::class)
class PushServiceShadow : ShadowService() {
    private val platform get() = (RuntimeEnvironment.getApplication() as PushLifecycleTestApplication).platform

    @Implementation
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) = platform.promote()

    @Implementation
    override fun stopSelf() = platform.stopUnconditionally()

    @Implementation
    override fun stopSelfResult(startId: Int): Boolean = platform.stop(startId)
}

/** Models the platform's accepted-vs-delivered start IDs and the foreground deadline. */
internal class PushServicePlatform {
    var latestStart = 0
        private set
    var delivering = 0
    var refusePromotion = false
    private var awaitingPromotion = false
    val calls = mutableListOf<String>()
    val stopped = mutableListOf<Int>()

    fun acceptStart() {
        latestStart++
        awaitingPromotion = true
    }

    fun promote() {
        // A synchronous refusal is not a successful promotion. Model the platform consuming
        // that attempt so the test can check our explicit failure disposition separately.
        awaitingPromotion = false
        if (refusePromotion) {
            calls += "refused:$delivering"
            throw SecurityException("FGS promotion refused")
        }
        calls += "promote:$delivering"
    }

    fun stopUnconditionally() {
        calls += "external-stop"
        check(!awaitingPromotion) { "Unconditional stop while the accepted FGS start awaits promotion" }
    }

    fun stop(startId: Int): Boolean {
        if (startId != latestStart) {
            calls += "stale:$startId"
            return false
        }
        check(!awaitingPromotion) { "Stop of start $startId while it awaits foreground promotion" }
        calls += "stop:$startId"
        stopped += startId
        return true
    }
}
