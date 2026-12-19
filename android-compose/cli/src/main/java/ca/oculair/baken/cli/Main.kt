package ca.oculair.baken.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import ca.oculair.baken.cli.commands.DumpTimelineCommand
import ca.oculair.baken.cli.commands.RecordCursorStateCommand
import ca.oculair.baken.cli.commands.ReplayCommand
import ca.oculair.baken.cli.commands.movecheck.nodeCommands
import ca.oculair.baken.cli.commands.AppServerServeCommand
import ca.oculair.baken.cli.commands.AgentMessageCommand
import ca.oculair.baken.cli.commands.AgentMessageSendCommand
import ca.oculair.baken.cli.commands.AppServerServeIrohCommand
import ca.oculair.baken.cli.commands.AppServerServeIrohStubCommand
import ca.oculair.baken.cli.commands.AppServerIrohDeviceGateCommand
import ca.oculair.baken.cli.commands.AppServerIrohProbeCommand
import ca.oculair.baken.cli.commands.AppServerIrohTwoClientProbeCommand
import ca.oculair.baken.cli.commands.AppServerSmokeCommand
import ca.oculair.baken.cli.commands.PeerCommand
import ca.oculair.baken.cli.commands.PeerGetCommand
import ca.oculair.baken.cli.commands.PeerInviteCommand
import ca.oculair.baken.cli.commands.PeerInviteListCommand
import ca.oculair.baken.cli.commands.PeerInviteRevokeCommand
import ca.oculair.baken.cli.commands.PeerSetAgentsCommand
import ca.oculair.baken.cli.commands.PeerListCommand
import ca.oculair.baken.cli.commands.PeerRenameCommand
import ca.oculair.baken.cli.commands.PeerRevokeCommand
import ca.oculair.baken.cli.commands.PeerSetCapabilitiesCommand
import ca.oculair.baken.cli.swarm.AgentsListCommand
import ca.oculair.baken.cli.swarm.MessagePendingCommand
import ca.oculair.baken.cli.swarm.MessageReadCommand
import ca.oculair.baken.cli.swarm.MessageSendCommand
import ca.oculair.baken.cli.swarm.MessageStatusCommand
import ca.oculair.baken.cli.swarm.SwarmGroupCommand
import ca.oculair.baken.cli.swarm.SwarmPairCommand
import ca.oculair.baken.cli.swarm.SwarmUnpairCommand

class LettaMobileCli : CliktCommand(name = "meridian") {
    override fun run() = Unit
}

object Main {
    @JvmStatic
    fun main(args: Array<String>) {
        ca.oculair.baken.util.Telemetry.installRecorder(ca.oculair.baken.util.TelemetryRecorder()).use {
            if (args.isEmpty()) {
                println(USAGE)
                return
            }
            // Before any command opens host state: data from before the rebrand moves into ~/.baken once.
            ca.oculair.baken.data.bakenhome.BakenHomeMigration.runAtStartup()
            LettaMobileCli()
                .subcommands(
                    nodeCommands(),
                    DumpTimelineCommand(),
                    ReplayCommand(),
                    RecordCursorStateCommand(),
                    AppServerServeCommand(),
                    AppServerServeIrohCommand(),
                    AgentMessageCommand().subcommands(AgentMessageSendCommand()),
                    PeerCommand().subcommands(
                        PeerInviteCommand(),
                        PeerListCommand(),
                        PeerGetCommand(),
                        PeerRenameCommand(),
                        PeerSetCapabilitiesCommand(),
                        PeerRevokeCommand(),
                        PeerInviteListCommand(),
                        PeerInviteRevokeCommand(),
                        PeerSetAgentsCommand(),
                    ),
                    AppServerServeIrohStubCommand(),
                    AppServerIrohProbeCommand(),
                    AppServerIrohTwoClientProbeCommand(),
                    AppServerIrohDeviceGateCommand(),
                    AppServerSmokeCommand(),
                    // letta-mobile-jvctq: talk to the agent swarm as a paired device.
                    SwarmPairCommand(),
                    SwarmUnpairCommand(),
                    SwarmGroupCommand("agents", "Agents this paired device may message.").subcommands(AgentsListCommand()),
                    SwarmGroupCommand("message", "Message an agent as this paired device, with staged delivery receipts.")
                        .subcommands(MessageSendCommand(), MessageReadCommand(), MessageStatusCommand(), MessagePendingCommand()),
                )
                .main(args)
        }
    }

    private val USAGE = """
        meridian - drive Baken transport and timeline code paths headlessly.

        Usage:
          ./gradlew :cli:run -PcliArgs="<command> [options]"

        Commands:
          dump-timeline  Fetch conversation history and emit stable timeline JSON.
          replay         Replay a recorded JSONL fixture through the reducer.
          record-cursor-state  Snapshot highest observed run cursors from a JSONL fixture.
          app-server-serve  Launch host letta app-server with optional WS auth.
          app-server-serve-iroh-stub  Hermetic stub app-server over Iroh for probe CI.
          app-server-iroh-probe  Run headless Iroh transport probe scenarios.
          app-server-iroh-device-gate  Assert on-device Iroh live-stream invariants from logcat + /proc/net/tcp.
          app-server-smoke  Send one turn through a running Letta App Server.
          pair / unpair  Pair this machine as a device with a one-time invite (or forget it).
          agents list    Agents this paired device may message.
          message send|read|status|pending  Message an agent over Iroh with staged receipts.

        Run with --help on any subcommand for details.
    """.trimIndent()
}
