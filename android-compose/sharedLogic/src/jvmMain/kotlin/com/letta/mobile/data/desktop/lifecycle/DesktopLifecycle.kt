package com.letta.mobile.data.desktop.lifecycle

import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.util.Telemetry
import dev.nucleusframework.autolaunch.AutoLaunch
import dev.nucleusframework.systeminfo.SystemInfo
import dev.nucleusframework.systeminfo.model.ConnectivityLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicLong

/** Host services for the initial window and the live network indicator. */
interface DesktopLifecycle {
    fun wasStartedAtLogin(): Boolean
    fun hostMetrics(): DesktopSystemSnapshot
    fun connectivity(): Flow<Boolean?>
}

/** Nucleus caches the login launch arguments before composing the first window. */
object NativeDesktopLifecycle : DesktopLifecycle {
    override fun wasStartedAtLogin(): Boolean = AutoLaunch.wasStartedAtLogin(emptyArray())

    override fun hostMetrics(): DesktopSystemSnapshot = readHostMetrics()

    override fun connectivity(): Flow<Boolean?> = SystemInfo.connectivityFlow().map { info ->
        info.isConnected.takeUnless { info.level == ConnectivityLevel.UNKNOWN }
    }.distinctUntilChanged()
}

/** The same persisted preference drives the Settings switch and the next login launch. */
class LoginWindowPreference(private val store: SecureSettingsStore) {
    var startHidden: Boolean
        get() = store.getString(KEY).toBoolean()
        set(value) = store.putString(KEY, value.toString())

    fun initiallyVisible(lifecycle: DesktopLifecycle): Boolean = !startHidden || !lifecycle.wasStartedAtLogin()

    private companion object {
        const val KEY = "desktop.startMinimizedAtLogin"
    }
}

/** Keeps activation requests made before the main window was attached. */
class DesktopWindowRestore {
    private val requested = MutableStateFlow(false)
    val restoreRequested: StateFlow<Boolean> = requested.asStateFlow()
    private var activate: (() -> Unit)? = null

    @Synchronized
    fun attach(action: () -> Unit) {
        activate = action
        if (requested.value) action()
    }

    @Synchronized
    fun show() {
        requested.value = true
        activate?.invoke()
    }
}

/** Records one monotonic interval per reported event-loop stall. */
class DesktopStallMonitor internal constructor(
    private val nowNanos: () -> Long,
    private val report: (Long?) -> Unit,
) {
    constructor(writeDiagnostic: (String) -> Unit) : this(System::nanoTime, { duration ->
        val event = if (duration == null) "unresponsive" else "responsive"
        writeDiagnostic(if (duration == null) "Desktop UI stopped responding" else "Desktop UI recovered after ${duration}ms")
        Telemetry.event("DesktopWatchdog", event, durationMs = duration, level = Telemetry.Level.WARN)
    })

    private val started = AtomicLong(UNSET)

    fun onUnresponsive() {
        if (started.compareAndSet(UNSET, nowNanos())) report(null)
    }

    fun onResponsive() {
        val start = started.getAndSet(UNSET)
        if (start != UNSET) report((nowNanos() - start) / NANOS_PER_MILLISECOND)
    }

    private companion object {
        const val UNSET = Long.MIN_VALUE
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
