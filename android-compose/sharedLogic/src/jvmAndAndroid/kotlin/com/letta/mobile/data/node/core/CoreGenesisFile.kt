package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.SignedMembershipOp
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** Stores the signed public bootstrap envelope and its id together, on desktop and Android alike. */
internal class CoreGenesisFile(private val directory: File) {
    fun loadOrCreate(sign: () -> SignedMembershipOp): SignedMembershipOp {
        val folder = Files.createDirectories(directory.toPath())
        return FileChannel.open(folder.resolve("genesis.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                val target = directory.resolve("genesis-v1.txt")
                if (target.exists()) read(target) else sign().also { write(target, it) }
            }
        }
    }

    private fun read(target: File): SignedMembershipOp {
        require(target.length() in 1..MAX_FILE_BYTES) { "invalid core genesis file length" }
        val lines = target.readLines()
        require(lines.size == 2 && lines.first().length == ID_HEX_LENGTH) { "invalid core genesis file" }
        return SignedMembershipOp(lines[0], lines[1].hexToByteArray())
    }

    private fun write(target: File, signed: SignedMembershipOp) {
        val temp = Files.createTempFile(directory.toPath(), "genesis-", ".tmp")
        try {
            // The same UTF-8 bytes as Files.writeString, which Android lacks before API 33.
            temp.toFile().writeText("${signed.opId}\n${signed.envelope.toHexString()}\n")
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
