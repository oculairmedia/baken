package ca.oculair.baken.performance

import ca.oculair.baken.util.attr
import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import androidx.metrics.performance.JankStats
import ca.oculair.baken.util.Telemetry
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import leakcanary.BackgroundThreadHeapAnalyzer
import leakcanary.EventListener
import leakcanary.EventListener.Event
import leakcanary.LeakCanary
import leakcanary.WorkManagerHeapAnalyzer

/** Debug-only JankStats, StrictMode and LeakCanary configuration. Release ships a no-op twin. */
object DebugPerformanceMonitor {
    private const val TAG_STRICT_MODE = "StrictMode"

    private val installed = AtomicBoolean(false)
    private val frameIndex = AtomicLong(0)
    private val jankStatsByActivity = Collections.synchronizedMap(WeakHashMap<Activity, JankStats>())

    /**
     * Single-threaded bounded executor for StrictMode violation handling.
     * We deliberately don't use Dispatchers.Default to avoid unbounded
     * coroutine creation during a jank storm — a single worker coalesces
     * bursts while still keeping violation recording off the main thread.
     */
    private val strictModeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "debug-strictmode").apply {
            isDaemon = true
        }
    }

    fun install(application: Application) {
        if (!installed.compareAndSet(false, true)) {
            return
        }

        SingleFlightHeapAnalyzer.install()
        installStrictMode()
        application.registerActivityLifecycleCallbacks(JankStatsLifecycleCallbacks())
        Telemetry.event(
            tag = "Perf",
            name = "debugInstrumentationEnabled",
            "strictMode" attr true,
            "jankStats" attr true,
            "leakCanary" attr true,
        )
    }

    private fun installStrictMode() {
        // ThreadPolicy.detectAll() includes detectNetwork(). Android
        // propagates the calling thread's StrictMode policy to threads
        // it spawns, so once we install on Main the kotlinx.coroutines
        // scheduler workers (created lazily from Main on first dispatch)
        // inherit detectNetwork. Every legitimate okhttp chunked-stream
        // read on those workers — including the timeline idle long-poll
        // subscribers and the vibesync stream — trips the violation,
        // which fires penaltyLog (~30 Log.d binder calls per hit) plus
        // penaltyListener (Telemetry.error). At the
        // typical idle-poll cadence that produces periodic ~150ms Main
        // stalls (visible as dropped taps in Settings). Build the policy
        // with the useful disk/resource detectors explicitly and skip
        // network, which we already verify by code review.
        val threadPolicyBuilder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectCustomSlowCalls()
            .detectResourceMismatches()
            .detectUnbufferedIo()
            .penaltyLog()
        val vmPolicyBuilder = StrictMode.VmPolicy.Builder()
            .detectAll()
            .penaltyLog()

        // penaltyListener is API 28+. On API 26-27 (our minSdk range
        // supports 26), fall through with penaltyLog() only — violations
        // still land in logcat.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            threadPolicyBuilder.penaltyListener(strictModeExecutor) { violation ->
                recordStrictModeViolation(policyType = "thread", violation = violation)
            }
            vmPolicyBuilder.penaltyListener(strictModeExecutor) { violation ->
                recordStrictModeViolation(policyType = "vm", violation = violation)
            }
        }

        // A thread policy binds only the thread that sets it; startup calls this on an IO-shared worker.
        val threadPolicy = threadPolicyBuilder.build()
        Handler(Looper.getMainLooper()).post { StrictMode.setThreadPolicy(threadPolicy) }
        StrictMode.setVmPolicy(vmPolicyBuilder.build())
    }

    private fun recordStrictModeViolation(policyType: String, violation: Throwable) {
        val violationType = violation.javaClass.simpleName
        val topFrame = violation.stackTrace.firstOrNull()
        Telemetry.error(
            tag = TAG_STRICT_MODE,
            name = "violation",
            throwable = violation,
            "policyType" attr policyType,
            "violationType" attr violationType,
            "sourceClass" attr topFrame?.className,
            "sourceMethod" attr topFrame?.methodName,
        )
    }

    private fun ensureJankStats(activity: Activity) {
        val existing = jankStatsByActivity[activity]
        if (existing != null) {
            existing.isTrackingEnabled = true
            return
        }

        val stats = trackSlowFrames(activity) { screenName, durationMs ->
            val currentFrameIndex = frameIndex.incrementAndGet()
            Telemetry.event(
                tag = "Jank",
                name = "frame",
                "screen" attr screenName,
                "frameIndex" attr currentFrameIndex,
                durationMs = durationMs,
                level = Telemetry.Level.WARN,
            )
        }
        jankStatsByActivity[activity] = stats
    }

    private class JankStatsLifecycleCallbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            ensureJankStats(activity)
        }

        override fun onActivityStarted(activity: Activity) {
            ensureJankStats(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            ensureJankStats(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            jankStatsByActivity[activity]?.isTrackingEnabled = false
        }

        override fun onActivityStopped(activity: Activity) {
            jankStatsByActivity[activity]?.isTrackingEnabled = false
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            jankStatsByActivity.remove(activity)?.isTrackingEnabled = false
        }
    }
}

/**
 * Keep the analysis and its admission gate in the same process lifetime. WorkManager can
 * replay pending analyses after process death, when the in-memory gate would be open again.
 * A handler thread alone would still queue every dump and include live Shark indexes in the next one.
 */
internal class SingleFlightHeapAnalyzer private constructor() : EventListener {
    private var activeId: String? = null
    private var restoreDumpHeap = false

    // Dumps and analysis results arrive on different threads. Never let an old result release a newer dump.
    @Synchronized
    override fun onEvent(event: Event) {
        when (event) {
            is Event.HeapDump -> if (activeId == null) start(event)
            is Event.HeapAnalysisDone<*> -> if (event.uniqueId == activeId) finish()
            else -> Unit
        }
    }

    private fun start(dump: Event.HeapDump) {
        activeId = dump.uniqueId
        restoreDumpHeap = LeakCanary.config.dumpHeap
        runCatching {
            LeakCanary.config = LeakCanary.config.copy(dumpHeap = false)
            BackgroundThreadHeapAnalyzer.onEvent(dump)
        }.onFailure { finish() }.getOrThrow()
    }

    private fun finish() {
        activeId = null
        LeakCanary.config = LeakCanary.config.copy(dumpHeap = restoreDumpHeap)
    }

    companion object {
        fun install() {
            val config = LeakCanary.config
            val gate = SingleFlightHeapAnalyzer()
            LeakCanary.config = config.copy(
                computeRetainedHeapSize = false,
                eventListeners = config.eventListeners.map { listener ->
                    when (listener) {
                        WorkManagerHeapAnalyzer, BackgroundThreadHeapAnalyzer -> gate
                        else -> listener
                    }
                },
            )
        }
    }
}
