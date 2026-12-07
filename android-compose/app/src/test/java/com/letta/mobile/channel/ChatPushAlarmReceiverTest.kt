package com.letta.mobile.channel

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
import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushTransportStartup
import com.letta.mobile.data.clientstore.BackgroundPushPreferences
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.push.policy.BackgroundPushPreference
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.platform.push.backgroundPushController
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

    @Before
    fun bindAndroidServices() {
        val notifications = mockk<NotificationManager>()
        every { notifications.areNotificationsEnabled() } returns true
        every { context.applicationContext } returns context
        every { context.packageName } returns "ca.oculair.meridian"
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
        val delivery = AndroidBackgroundPush(context, transport, settings, heartbeat, mockk(relaxed = true), PushTransportStartup { })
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
