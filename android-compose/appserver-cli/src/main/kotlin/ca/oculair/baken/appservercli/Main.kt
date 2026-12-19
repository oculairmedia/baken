package ca.oculair.baken.appservercli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands

class AppServerCli : CliktCommand(name = "meridian-app-server") {
    override fun run() = Unit
}

object Main {
    @JvmStatic
    fun main(args: Array<String>) {
        ca.oculair.baken.util.Telemetry.installRecorder(ca.oculair.baken.util.TelemetryRecorder()).use {
            AppServerCli()
                .subcommands(
                    AppServerServeCommand(),
                    AppServerSmokeCommand(),
                )
                .main(args)
        }
    }
}
