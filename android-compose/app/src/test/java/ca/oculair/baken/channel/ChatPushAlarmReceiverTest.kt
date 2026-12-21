package ca.oculair.baken.channel

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ChatPushAlarmReceiverTest {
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
        every { ContextCompat.startForegroundService(context, any()) } returns Unit

        mockkStatic(Context::backgroundPushController)
    }

    @After
    fun releaseAndroidServices() {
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

        io.mockk.clearMocks(context, answers = false)
        turns.terminate(conversation, turn, ActiveTurnTerminalKind.Finished)
        runCurrent()
        assertFalse(delivery.needsService())
        verify(exactly = 1) { context.stopService(any()) }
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
        io.mockk.clearMocks(context, answers = false)
        lifecycle(RuntimeRunStatus.Failed, "App Server turn idle for 300000ms (no terminal stop_reason)")
        runCurrent()
        assertFalse(delivery.needsService())
        verify(exactly = 1) { context.stopService(any()) }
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
        every { context.stopService(any()) } returns false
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
        every { context.stopService(any()) } returns false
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
