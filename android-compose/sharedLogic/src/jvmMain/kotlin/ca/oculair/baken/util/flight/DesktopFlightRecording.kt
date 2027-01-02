package ca.oculair.baken.util.flight

import ca.oculair.baken.data.voice.audio.desktop.lineTrace
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.TelemetryRecorder
import kotlinx.coroutines.CoroutineScope

/**
 * The desktop app's telemetry for its lifetime: a fresh [TelemetryRecorder] history plus the flight record in
 * `~/.baken/logs/flight-record.log`, beside the local runtime's log, written from [scope] (the scope `main` owns for
 * the process). Closing the result stops both; the record's writer then writes what is waiting and ends.
 */
fun installDesktopTelemetry(build: String, scope: CoroutineScope): AutoCloseable {
    val recorder = TelemetryRecorder()
    val history = Telemetry.installRecorder(recorder)
    val flight = installFileFlightRecording(recorder, ca.oculair.baken.data.bakenhome.BakenHome.file("logs"), build, scope)
    lineTrace = { code -> Telemetry.event("VoiceMode", "audio.line", "code" attr code) }
    return AutoCloseable {
        lineTrace = {}
        flight.close()
        history.close()
    }
}
