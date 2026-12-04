package com.letta.mobile.data.smoke

import com.letta.mobile.data.shell.ShellRouteWalk
import com.letta.mobile.data.transport.iroh.readiness.IrohReadinessProbe
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A launch nobody drives by hand (a CI smoke, native-image metadata tracing), run once the main
 * window is up. Each step runs only when the launch asks for it: the native probes when it names a
 * report file or a page walk, Iroh readiness when it names a marker file, and the page walk last.
 */
object UnattendedLaunch {
    private val IROH_READY_TIMEOUT = 60.seconds

    /**
     * Probes [probes] and [extraProbes], proves Iroh is up, then walks every page through [openLink],
     * hands the dwell to [afterWalk] (a surface the walk cannot open by link) and quits with [exit].
     */
    suspend fun run(
        probes: List<NativeProbeSet>,
        extraProbes: Map<String, suspend () -> String>,
        openLink: (link: String) -> Unit,
        afterWalk: suspend (dwell: Duration) -> Unit,
        exit: () -> Unit,
    ) {
        val report = NativeProbeRun.requestedReport()
        val dwell = ShellRouteWalk.requestedDwell()
        if (report != null || dwell != null) {
            val results = NativeProbeRun.runAll(probes, extraProbes)
            report?.let { NativeProbeRun.report(it, results) }
        }
        IrohReadinessProbe.requestedMarker()?.let { IrohReadinessProbe.report(it, timeout = IROH_READY_TIMEOUT) }
        if (dwell == null) return
        ShellRouteWalk.walk(dwell, openLink)
        afterWalk(dwell)
        exit()
    }
}
