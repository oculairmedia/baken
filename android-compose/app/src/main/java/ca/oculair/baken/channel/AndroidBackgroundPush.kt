package ca.oculair.baken.channel

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import ca.oculair.baken.data.clientstore.BackgroundPushPreferences
import ca.oculair.baken.data.push.PushTransport
import ca.oculair.baken.data.push.PushTransportStartup
import ca.oculair.baken.data.push.policy.PhoneBackgroundDelivery
import ca.oculair.baken.data.push.policy.BackgroundPushPreference
import ca.oculair.baken.data.push.policy.needsLiveReplyDelivery
import ca.oculair.baken.data.push.policy.shouldRunForegroundPushService
import ca.oculair.baken.data.session.SessionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@Singleton
class AndroidBackgroundPush @Inject constructor(
    @param:ApplicationContext private val context: Context,
    override val transport: PushTransport,
    private val settings: BackgroundPushPreferences,
    private val heartbeat: ChannelHeartbeatScheduler,
    private val approvals: AndroidApprovalAttention,
    private val pushStartup: PushTransportStartup,
    private val sessions: dagger.Lazy<SessionManager>,
) : PhoneBackgroundDelivery {
    override val preference = settings.preference
    private val permission = MutableStateFlow(notificationsAllowed())
    override val notificationPermission = permission
    override val canRequestBatteryExemption: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) ==
            PackageManager.PERMISSION_GRANTED

    override suspend fun distributors() = withContext(Dispatchers.IO) { transport.availableDistributors() }

    private var lastFallback: Boolean? = null
    private var lastService: Boolean? = null
    // Each idle transition invalidates the running service's lease, even if a whole
    // busy/idle cycle occurs before the service's main-thread collector can run.
    private val idleGeneration = MutableStateFlow(0L)
    internal val serviceIdleSignals = idleGeneration.asStateFlow()
    private var liveReply = false
    private var observer: Job? = null

    @Synchronized
    override fun start(scope: CoroutineScope) {
        if (observer?.isActive == true) return
        permission.value = notificationsAllowed()
        approvals.start(scope, ::allowsIncomingPush)
        observer = scope.launch {
            launch {
                sessions.get().currentGraph.collectLatest { graph ->
                    graph.needsLiveReplyDelivery().collect { updateReply(it) }
                }
            }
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

    @Synchronized
    internal fun needsService(): Boolean = needsFallback() || (liveReply && allowsIncomingPush())

    /** Recheck queued idle signals under the same lock used for reply changes and app starts. */
    @Synchronized
    internal fun stopIfServiceIdle(stopLatestStart: () -> Boolean): Boolean {
        if (needsService()) return false
        if (stopLatestStart()) lastService = false
        return true
    }

    @Synchronized
    private fun updateReply(active: Boolean) {
        liveReply = active
        applyFallback(activityResumed = false)
    }

    override fun reconcile(activityResumed: Boolean) {
        permission.value = notificationsAllowed()
        applyFallback(activityResumed)
    }

    private val appStarted: Boolean
        get() = ProcessLifecycleOwner.get().lifecycle.currentStateFlow.value.isAtLeast(Lifecycle.State.STARTED)

    @Synchronized
    private fun applyFallback(activityResumed: Boolean) {
        val fallback = needsFallback()
        if (lastFallback != fallback) updateRecovery(fallback)
        val service = needsService()
        val changed = lastService != service
        lastService = service
        if (!service) {
            if (changed) idleGeneration.value++
            return
        }
        val enabledWhileForeground = changed && appStarted
        if (activityResumed || enabledWhileForeground) {
            ChatPushService.start(context, scheduleRecoveryAlarm = false)
        }
    }

    /** Only persistent fallback needs periodic recovery. A live turn never starts a new alarm chain. */
    private fun updateRecovery(fallback: Boolean) {
        lastFallback = fallback
        if (fallback) {
            heartbeat.schedule()
            ChatPushAlarmScheduler.schedule(context)
        } else {
            ChatPushAlarmScheduler.cancel(context)
            heartbeat.cancel()
        }
    }
}
