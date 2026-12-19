package ca.oculair.baken.ui.components.beam.telemetry

import ca.oculair.baken.ui.components.beam.BeamShaderDiagnostics
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr

/** Installs shader failure reporting before composing beams. */
fun installBeamShaderTelemetry() {
    BeamShaderDiagnostics.reportFailure = { failure ->
        Telemetry.event(
            "BorderBeam", "shader.compileFailed",
            "error" attr (failure.message ?: failure::class.simpleName.orEmpty()),
            level = Telemetry.Level.WARN,
        )
    }
}
