package com.letta.mobile.channel

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.letta.mobile.data.clientstore.BackgroundPushPreferences
import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushTransportStartup
import com.letta.mobile.data.push.policy.PhoneBackgroundDelivery
import com.letta.mobile.data.push.policy.BackgroundPushPreference
import com.letta.mobile.data.push.policy.shouldRunForegroundPushService
import com.letta.mobile.data.storage.SecureSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Singleton
class AndroidBackgroundPush @Inject constructor(
    @param:ApplicationContext private val context: Context,
    override val transport: PushTransport,
    store: SecureSettingsStore,
    private val heartbeat: ChannelHeartbeatScheduler,
    private val approvals: AndroidApprovalAttention,
    private val pushStartup: PushTransportStartup,
) : PhoneBackgroundDelivery {
    private val settings = BackgroundPushPreferences(store)
    override val preference = settings.preference
    private val permission = MutableStateFlow(notificationsAllowed())
    override val notificationPermission = permission
    override val canRequestBatteryExemption: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) ==
            PackageManager.PERMISSION_GRANTED

    override suspend fun distributors() = withContext(Dispatchers.IO) { transport.availableDistributors() }

    private var lastFallback: Boolean? = null
    private var observer: Job? = null

    @Synchronized
    override fun start(scope: CoroutineScope) {
        if (observer?.isActive == true) return
        permission.value = notificationsAllowed()
        approvals.start(scope, ::allowsIncomingPush)
        observer = scope.launch {
            launch {
                combine(preference, transport.status, permission, ::shouldRunForegroundPushService)
                    .distinctUntilChanged()
                    .collect { applyFallback(activityResumed = false) }
            }
            observeRegistrationPolicy(scope)
        }
    }

    private suspend fun observeRegistrationPolicy(scope: CoroutineScope) {
        var applied: Boolean? = null
        combine(preference, permission, ::allowsWebPush).distinctUntilChanged().collect {
            val starting = applied == null
            // A permission or mode change can race the suspending registration update.
            do {
                val enabled = allowsIncomingPush()
                if (applied != enabled) transport.setEnabled(enabled)
                applied = enabled
            } while (applied != allowsIncomingPush())
            if (starting) pushStartup.start(scope)
        }
    }

    override fun select(mode: BackgroundPushPreference) {
        settings.set(mode)
        reconcile()
    }

    override fun allowsIncomingPush(): Boolean = allowsWebPush(preference.value, notificationsAllowed())

    private fun allowsWebPush(mode: BackgroundPushPreference, allowed: Boolean): Boolean =
        allowed && mode != BackgroundPushPreference.Disabled

    fun notificationsAllowed(): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    override fun needsFallback(): Boolean =
        shouldRunForegroundPushService(preference.value, transport.status.value, notificationsAllowed())

    override fun reconcile(activityResumed: Boolean) {
        permission.value = notificationsAllowed()
        applyFallback(activityResumed)
    }

    private fun appStarted(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentStateFlow.value.isAtLeast(Lifecycle.State.STARTED)

    @Synchronized
    private fun applyFallback(activityResumed: Boolean) {
        val fallback = needsFallback()
        val changed = lastFallback != fallback
        lastFallback = fallback
        if (!fallback) {
            if (changed) {
                ChatPushAlarmScheduler.cancel(context)
                heartbeat.cancel()
                context.stopService(Intent(context, ChatPushService::class.java))
            }
            return
        }
        if (changed) {
            heartbeat.schedule()
            ChatPushAlarmScheduler.schedule(context)
        }
        val enabledWhileForeground = changed && appStarted()
        if (activityResumed || enabledWhileForeground) {
            ChatPushService.start(context, scheduleRecoveryAlarm = false)
        }
    }
}
