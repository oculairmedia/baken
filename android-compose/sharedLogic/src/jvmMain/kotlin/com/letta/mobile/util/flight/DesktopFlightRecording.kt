package com.letta.mobile.util.flight

import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.TelemetryRecorder
import kotlinx.coroutines.CoroutineScope

/**
 * The desktop app's telemetry for its lifetime: a fresh [TelemetryRecorder] history plus the flight record in
 * `~/.baken/logs/flight-record.log`, beside the local runtime's log, written from [scope] (the scope `main` owns for
 * the process). Closing the result stops both; the record's writer then writes what is waiting and ends.
 */
fun installDesktopTelemetry(build: String, scope: CoroutineScope): AutoCloseable {
    val recorder = TelemetryRecorder()
    val history = Telemetry.installRecorder(recorder)
    val flight = installFileFlightRecording(recorder, com.letta.mobile.data.bakenhome.BakenHome.file("logs"), build, scope)
    return AutoCloseable {
        flight.close()
        history.close()
    }
}
