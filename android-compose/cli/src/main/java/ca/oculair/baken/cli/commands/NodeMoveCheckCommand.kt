package ca.oculair.baken.cli.commands.movecheck

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import java.io.File
import kotlinx.coroutines.runBlocking

internal fun nodeCommands() = object : CliktCommand(name = "node") {
    override fun run() = Unit
}.subcommands(NodeMoveCheck(), PrepareMoveCheck())

private class NodeMoveCheck : CliktCommand(name = "move-check") {
    private val first by option("--a", envvar = "BAKEN_MOVE_CHECK_A").required()
    private val second by option("--b", envvar = "BAKEN_MOVE_CHECK_B").required()
    private val stage by option("--stage").default("1")

    override fun run() {
        require(stage in setOf("1", "2"))
        val out = File(env("OUT")).apply { mkdirs() }
        val record = out.resolve("record.json")
        require(!record.exists()) { "Choose a fresh output directory" }
        val source = host(first, "A")
        val pairedTurn = if (stage == "1" && System.getenv("BAKEN_MOVE_CHECK_PAIRED_TURN") == "1") {
            check(System.getenv("GITHUB_ACTIONS") == "true")
            PrepareMoveCheck.requireScratchHosts(File(env("ROOT")), first, second)
            source::pairedTurn
        } else {
            null
        }
        val driver = MoveCheckDriver(source, host(second, "B"), MoveReport(record), pairedTurn)
        if (!runBlocking { driver.run() }) throw ProgramResult(1)
    }

    private fun host(peer: String, side: String): LiveMoveHost {
        val directory = File(env("ROOT"), side.lowercase())
        val token = System.getenv("BAKEN_MOVE_CHECK_TOKEN_$side").orEmpty()
        val dial = MoveDial(peer, directory.resolve("client.key"), token, direct = stage == "1")
        return LiveMoveHost(dial, directory, File(env("MODEL_LOG_$side")), File(env("OBSERVER")))
    }

    private fun env(suffix: String) = checkNotNull(System.getenv("BAKEN_MOVE_CHECK_$suffix"))
}
