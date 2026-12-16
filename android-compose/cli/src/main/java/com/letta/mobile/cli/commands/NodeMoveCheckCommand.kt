package com.letta.mobile.cli.commands.movecheck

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
        val target: MoveHost = if (stage == "2") remoteHost(second, out) else host(second, "B")
        val barrier = if (stage == "2") MoveCheckBarrier.fromEnvironment() else MoveCheckBarrier.Disabled
        val driver = MoveCheckDriver(source, target, MoveReport(record), barrier, pairedTurn)
        if (!runBlocking { driver.run() }) throw ProgramResult(1)
    }

    private fun host(peer: String, side: String): LiveMoveHost {
        val directory = File(env("ROOT"), side.lowercase())
        val token = System.getenv("BAKEN_MOVE_CHECK_TOKEN_$side").orEmpty()
        val dial = MoveDial(peer, directory.resolve("client.key"), token, direct = true)
        return LiveMoveHost(dial, directory, File(env("MODEL_LOG_$side")), File(env("OBSERVER")))
    }

    private fun remoteHost(peer: String, scratch: File): MoveHost {
        // The controller's identity key never crosses SSH; B receives only read-only commands.
        val localRoot = File(env("ROOT"), "b")
        val local = LiveMoveHost(
            MoveDial(peer, localRoot.resolve("client.key"), System.getenv("BAKEN_MOVE_CHECK_TOKEN_B").orEmpty(), direct = true),
            File(env("ROOT"), "b"), File(env("MODEL_LOG_A")), File(env("OBSERVER")),
        )
        return SshMoveHost(
            local,
            env("STAGE2_HOST_B"),
            env("STAGE2_ROOT_B"),
            env("STAGE2_MODEL_LOG_B"),
            File(env("OBSERVER")),
            scratch,
        )
    }

    private fun env(suffix: String) = checkNotNull(System.getenv("BAKEN_MOVE_CHECK_$suffix"))
}
