package ca.oculair.baken.web

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import kotlinx.browser.document
import ca.oculair.baken.ui.components.beam.telemetry.installBeamShaderTelemetry

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    installBeamShaderTelemetry()
    val telemetryRecorder = ca.oculair.baken.util.TelemetryRecorder()
    val telemetryRecording = ca.oculair.baken.util.Telemetry.installRecorder(telemetryRecorder)
    kotlinx.browser.window.addEventListener("pagehide", { telemetryRecording.close() })
    val body = document.body ?: return
    ComposeViewport(body) {
        LettaWebApp(telemetryRecorder)
    }
}
