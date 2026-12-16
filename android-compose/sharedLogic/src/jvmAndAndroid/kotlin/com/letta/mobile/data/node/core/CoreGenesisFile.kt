package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.SignedMembershipOp
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Stores the signed public bootstrap envelope and its id together, on desktop and Android alike. */
internal class CoreGenesisFile(private val directory: File) {
    fun loadOrCreate(sign: () -> SignedMembershipOp): SignedMembershipOp = locked { target ->
        if (!Files.notExists(target.toPath(), NOFOLLOW_LINKS)) return@locked read(target)
        // Older explicitly bootstrapped stores can lack the marker. Only the original signed
        // bootstrap can recover it. Generating a second genesis would strand the existing log.
        check(Files.notExists(directory.resolve("node.sqlite").toPath(), NOFOLLOW_LINKS)) {
            "Existing core store requires its original signed membership bootstrap"
        }
        sign().also { write(target, it) }
    }

    /** Keep the same lock as local founding until the running store has accepted the signed genesis. */
    suspend fun startWithGenesis(
        genesis: SignedMembershipOp,
        start: suspend () -> String,
        stop: suspend () -> Unit,
        validate: suspend (String) -> Unit,
    ): String = locked { target ->
        val missing = Files.notExists(target.toPath(), NOFOLLOW_LINKS)
        if (!missing) {
            val saved = read(target)
            require(saved.opId == genesis.opId && saved.envelope.contentEquals(genesis.envelope)) {
                "Bootstrap conflicts with the saved core genesis"
            }
        }
        require(genesis.envelope.size * 2L + ID_HEX_LENGTH + 2 <= MAX_FILE_BYTES) { "Core genesis is too large" }
        val id = start()
        var committed = false
        try {
            validate(id)
            if (missing) write(target, genesis)
            committed = true
            id
        } finally {
            if (!committed) withContext(NonCancellable) { stop() }
        }
    }

    private inline fun <T> locked(action: (File) -> T): T {
        val folder = Files.createDirectories(directory.toPath())
        return FileChannel.open(folder.resolve("genesis.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use { action(directory.resolve("genesis-v1.txt")) }
        }
    }

    private fun read(target: File): SignedMembershipOp {
        require(target.length() in 1..MAX_FILE_BYTES) { "invalid core genesis file length" }
        val lines = target.readLines()
        require(lines.size == 2 && lines.first().length == ID_HEX_LENGTH) { "invalid core genesis file" }
        require(lines[1].isNotEmpty()) { "invalid core genesis envelope" }
        return SignedMembershipOp(lines[0].hexToByteArray().toHexString(), lines[1].hexToByteArray())
    }

    private fun write(target: File, signed: SignedMembershipOp) {
        val temp = Files.createTempFile(directory.toPath(), "genesis-", ".tmp")
        try {
            // The same UTF-8 bytes as Files.writeString, which Android lacks before API 33.
            temp.toFile().writeText("${signed.opId}\n${signed.envelope.toHexString()}\n")
            check(Files.notExists(target.toPath(), NOFOLLOW_LINKS)) { "Core genesis appeared during startup" }
            try {
                Files.move(temp, target.toPath(), ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target.toPath())
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private companion object {
        const val ID_HEX_LENGTH = 64
        const val MAX_FILE_BYTES = 64L * 1024
    }
}
