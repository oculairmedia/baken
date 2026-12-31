package ca.oculair.baken.data.node.managed.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Only the server dispatch path grants this permission, never the incoming record stream. */
internal class NoticePlacements(private val root: Path?) {
    fun grant(peer: String, key: HolderRecordKey): Boolean = try {
        remember(peer, key)
        has(peer, key)
    } catch (_: java.io.IOException) {
        ca.oculair.baken.util.Telemetry.event("HolderTurns", "grant.failed", level = ca.oculair.baken.util.Telemetry.Level.WARN)
        false
    }

    fun remember(peer: String, key: HolderRecordKey) {
        val file = path(peer, key) ?: return
        if (!Files.isRegularFile(file)) AtomicJsonFile.write(file, "true", requireAtomic = true)
    }

    fun has(peer: String, key: HolderRecordKey): Boolean = path(peer, key)?.let { Files.isRegularFile(it) } == true

    private fun path(peer: String, key: HolderRecordKey): Path? {
        val identity = "$peer\n${key.agent}\n${key.conversation}\n${key.epoch}"
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        return root?.resolve("$hash.placement")
    }
}
