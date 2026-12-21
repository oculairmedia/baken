package ca.oculair.baken.performance

import ca.oculair.baken.util.attr
import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.util.Telemetry
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

object ProductionJankStatsMonitor {
    internal const val FRAME_BUDGET_MS = 16L
    private const val SESSION_SAMPLE_RATE = 0.01

    private val installed = AtomicBoolean(false)
    private val trackedActivities =
        Collections.synchronizedMap(WeakHashMap<Activity, JankStats>())

    fun install(application: Application) {
        if (BuildConfig.BUILD_TYPE != "release") {
            return
        }
        if (!installed.compareAndSet(false, true)) {
            return
        }

        val sampleRate = SESSION_SAMPLE_RATE
        val sampled = JankSessionSampler.shouldSample(sampleRate)
        if (!sampled) {
            Telemetry.event(
                tag = "Perf",
                name = "prodJankStatsSkipped",
                "sampleRate" attr sampleRate,
                "buildType" attr BuildConfig.BUILD_TYPE,
            )
            return
        }

        application.registerActivityLifecycleCallbacks(JankStatsLifecycleCallbacks())
        Telemetry.event(
            tag = "Perf",
            name = "prodJankStatsEnabled",
            "sampleRate" attr sampleRate,
            "buildType" attr BuildConfig.BUILD_TYPE,
            "frameBudgetMs" attr FRAME_BUDGET_MS,
        )
    }

    private fun ensureJankStats(activity: Activity) {
        val existing = trackedActivities[activity]
        if (existing != null) {
            existing.isTrackingEnabled = true
            return
        }

        val stats = trackSlowFrames(activity) { screenName, durationMs ->
            Telemetry.event(
                tag = "Jank",
                name = "frame.sampled",
                "screen" attr screenName,
                "durationMs" attr durationMs,
                level = Telemetry.Level.INFO,
            )
        }
        trackedActivities[activity] = stats
    }

    private class JankStatsLifecycleCallbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) {
            ensureJankStats(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            ensureJankStats(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            trackedActivities[activity]?.isTrackingEnabled = false
        }

        override fun onActivityStopped(activity: Activity) {
            trackedActivities[activity]?.isTrackingEnabled = false
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            trackedActivities.remove(activity)?.isTrackingEnabled = false
        }
    }
}

object JankSessionSampler {
    fun shouldSample(sampleRate: Double, draw: Double = Random.nextDouble()): Boolean {
        if (sampleRate <= 0.0) return false
        if (sampleRate >= 1.0) return true
        return draw < sampleRate
    }
}

internal fun trackSlowFrames(activity: Activity, onFrame: (String, Long) -> Unit): JankStats {
    val screenName = activity.javaClass.simpleName
    val state = PerformanceMetricsState.getHolderForHierarchy(activity.window.decorView).state
    state?.putState("screen", screenName)
    state?.putState("activity", screenName)
    return JankStats.createAndTrack(activity.window) { frame ->
        slowFrameDurationMs(frame.isJank, frame.frameDurationUiNanos)?.let { onFrame(screenName, it) }
    }
}

internal fun slowFrameDurationMs(isJank: Boolean, durationNanos: Long): Long? {
    if (!isJank) return null
    return TimeUnit.NANOSECONDS.toMillis(durationNanos).takeIf { it > ProductionJankStatsMonitor.FRAME_BUDGET_MS }
}
