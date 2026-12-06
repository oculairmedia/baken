package com.letta.mobile.ui.notify

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.notification.AuthorizationOption
import dev.nucleusframework.notification.AuthorizationStatus
import dev.nucleusframework.notification.NotificationCenter
import dev.nucleusframework.notification.common.NotificationManager
import dev.nucleusframework.notification.common.NotificationResult
import dev.nucleusframework.notification.common.notification
import dev.nucleusframework.notification.windows.DismissalReason
import dev.nucleusframework.notification.windows.ShortcutPolicy
import dev.nucleusframework.notification.windows.ToastNotificationListener
import dev.nucleusframework.notification.windows.WindowsNotificationCenter
import dev.nucleusframework.notification.windows.toast
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** The desktop host's notification delivery, authorization and activation lifecycle. */
interface DesktopNotifications : AutoCloseable {
    /** Called when an older notification is activated after its reply handler has gone. */
    var onActivationFallback: (() -> Unit)?

    /** Initializes the native backend and requests authorization when needed. Call off the UI thread. */
    suspend fun initialize(): Boolean

    /** Sends the settings test notification and returns a status for display. */
    fun sendTest(onActivated: () -> Unit, onRejected: () -> Unit): String

    /** Delivers a completion notification. A null reply opens the conversation. */
    fun sendCompletion(agent: String, message: String, onReply: (String?) -> Unit)

    /** Delivers a notice with an optional button that performs the same action as its body. */
    fun sendNotice(title: String, message: String, onActivated: () -> Unit, actionLabel: String? = null)
}

/** Creates a notification adapter whose activation callbacks run in [callbackScope]. */
fun nucleusDesktopNotifications(callbackScope: CoroutineScope, appName: String, windowsAppId: String): DesktopNotifications =
    NucleusDesktopNotifications(callbackScope, appName, windowsAppId)

internal interface NotificationStartup {
    fun initializeIdentity(): Boolean
    fun initializeDispatcher()
    fun isAvailable(): Boolean
    suspend fun authorize(): Boolean
}

internal suspend fun NotificationStartup.startNotifications(): Boolean {
    val identityReady = initializeIdentity()
    initializeDispatcher()
    if (!identityReady || !isAvailable()) return false
    return authorize()
}

private class NucleusDesktopNotifications(
    private val callbackScope: CoroutineScope,
    private val appName: String,
    private val windowsAppId: String,
) : DesktopNotifications, NotificationStartup {
    @Volatile
    override var onActivationFallback: (() -> Unit)? = null

    @Volatile
    private var closed = false
    private val registrationLock = Any()
    private var listenerRegistered = false
    private val replies = ToastReplyHandlers()

    override suspend fun initialize(): Boolean = startNotifications()

    override fun initializeIdentity(): Boolean {
        if (Platform.Current != Platform.Windows) return !closed
        if (!WindowsNotificationCenter.initialize(windowsAppId, appName, shortcutPolicy = ShortcutPolicy.REQUIRE_CREATE)) {
            return false
        }
        return synchronized(registrationLock) {
            if (closed) return@synchronized false
            if (!listenerRegistered) {
                WindowsNotificationCenter.addListener(windowsListener)
                listenerRegistered = true
            }
            true
        }
    }

    override fun initializeDispatcher() = NotificationManager.initialize()

    override fun isAvailable(): Boolean = !closed && NotificationManager.isAvailable()

    override suspend fun authorize(): Boolean {
        if (Platform.Current != Platform.MacOS) return !closed
        if (!NotificationCenter.isAvailable) return false
        return resolveMacNotificationAuthorization(::macAuthorizationStatus, ::requestMacAuthorization)
    }

    override fun sendTest(onActivated: () -> Unit, onRejected: () -> Unit): String {
        if (closed) return "Desktop notifications are unavailable."
        val result = notification(
            title = appName,
            message = "Native notifications are connected.",
            onActivated = { activate(onActivated) },
            onFailed = { activate(onRejected) },
        ).send()
        return when (result) {
            is NotificationResult.Success -> "Test notification sent."
            is NotificationResult.Failure -> "Notification failed: ${result.reason}"
        }
    }

    override fun sendCompletion(agent: String, message: String, onReply: (String?) -> Unit) {
        if (closed) return
        if (Platform.Current == Platform.Windows && WindowsNotificationCenter.isAvailable) {
            showWindowsReplyToast(agent, message, onReply)
        } else {
            // The pinned macOS common dispatcher owns the delegate and exposes only buttons.
            sendNotice(agent, message, onActivated = { onReply(null) }, actionLabel = "Reply")
        }
    }

    override fun sendNotice(title: String, message: String, onActivated: () -> Unit, actionLabel: String?) {
        if (closed) return
        notification(title = title, message = message, onActivated = { activate(onActivated) }) {
            if (actionLabel != null) button(actionLabel) { activate(onActivated) }
        }.send()
    }

    private fun showWindowsReplyToast(agent: String, message: String, onReply: (String?) -> Unit) {
        val tag = replies.register(onReply) ?: return
        val content = toast {
            visual {
                text(agent)
                text(message)
            }
            actions {
                textBox(id = TOAST_REPLY_INPUT_ID, placeholder = "Reply to $agent…")
                button(content = "Reply", arguments = TOAST_REPLY_ARGUMENT, inputId = TOAST_REPLY_INPUT_ID)
            }
        }
        WindowsNotificationCenter.show(content, tag, TOAST_GROUP) { error ->
            if (error != null) replies.remove(tag)
        }
    }

    private val windowsListener = object : ToastNotificationListener {
        override fun onActivated(tag: String, group: String, arguments: String, userInputs: Map<String, String>) {
            if (group != TOAST_GROUP) return
            val handler = replies.remove(tag)
            val text = userInputs[TOAST_REPLY_INPUT_ID]?.takeIf { it.isNotBlank() }
            activate { if (handler != null) handler(text) else onActivationFallback?.invoke() }
        }

        override fun onDismissed(tag: String, group: String, reason: DismissalReason) {
            // A timed-out banner can still be activated in Action Center.
            if (group == TOAST_GROUP && reason != DismissalReason.TIMED_OUT) replies.remove(tag)
        }

        override fun onFailed(tag: String, group: String, errorCode: Int) {
            if (group == TOAST_GROUP) replies.remove(tag)
        }
    }

    private fun activate(action: () -> Unit) {
        callbackScope.launch { if (!closed) action() }
    }

    override fun close() {
        synchronized(registrationLock) {
            closed = true
            onActivationFallback = null
            replies.close()
            if (listenerRegistered) {
                WindowsNotificationCenter.removeListener(windowsListener)
                listenerRegistered = false
            }
        }
    }
}

internal class ToastReplyHandlers(
    private val limit: Int = 64,
    private val sessionId: String = UUID.randomUUID().toString().take(12),
) {
    private val callbacks = LinkedHashMap<String, (String?) -> Unit>()
    private var sequence = 0L
    private var closed = false

    @Synchronized
    fun register(callback: (String?) -> Unit): String? {
        if (closed) return null
        val tag = "letta-$sessionId-${++sequence}"
        callbacks[tag] = callback
        if (callbacks.size > limit) callbacks.remove(callbacks.keys.first())
        return tag
    }

    @Synchronized
    fun remove(tag: String): ((String?) -> Unit)? = callbacks.remove(tag)

    @Synchronized
    fun close() {
        closed = true
        callbacks.clear()
    }
}

internal suspend fun resolveMacNotificationAuthorization(
    lookup: suspend () -> AuthorizationStatus,
    request: suspend () -> Boolean,
): Boolean {
    // Bound the passive lookup, but leave time for the user to answer the OS prompt.
    val status = withTimeoutOrNull(30.seconds) { lookup() }
    return when (status) {
        AuthorizationStatus.NOT_DETERMINED -> request()
        AuthorizationStatus.AUTHORIZED, AuthorizationStatus.PROVISIONAL, AuthorizationStatus.EPHEMERAL -> true
        else -> false
    }
}

private suspend fun macAuthorizationStatus(): AuthorizationStatus = suspendCancellableCoroutine { continuation ->
    NotificationCenter.getNotificationSettings { continuation.resume(it.authorizationStatus) }
}

private suspend fun requestMacAuthorization(): Boolean {
    if (!NotificationCenter.isAvailable) return false
    return suspendCancellableCoroutine { continuation ->
        NotificationCenter.requestAuthorization(
            setOf(AuthorizationOption.ALERT, AuthorizationOption.SOUND, AuthorizationOption.BADGE),
        ) { granted, _ -> continuation.resume(granted) }
    }
}

private const val TOAST_REPLY_INPUT_ID = "letta-toast-reply"
private const val TOAST_REPLY_ARGUMENT = "letta-reply"
private const val TOAST_GROUP = "letta-agent-finished"
