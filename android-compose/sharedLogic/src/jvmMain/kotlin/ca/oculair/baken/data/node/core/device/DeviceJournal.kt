package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.core.ffi.verifyDeviceChain
import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import java.io.File
import java.security.SecureRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun demand(ok: Boolean, outcome: String = "CONFLICT") {
    if (!ok) throw JoinDenied(outcome)
}

internal fun randomKey() = ByteArray(32).also(SecureRandom()::nextBytes)

internal fun DevicePins.checkAgainst(owner: DevicePins) {
    val ids = setOf(shell, core, owner.shell, owner.core)
    demand(ids.size == 4 && ids.all { it.matches(Regex("[0-9a-f]{64}")) })
}

@Serializable
internal data class DeviceJournal(
    val owner: DevicePins,
    val chain: String,
    val head: String,
    val generation: Long = 0,
    val phase: JournalPhase = JournalPhase.EMPTY,
    val peer: DevicePins? = null,
    val retired: Set<String> = emptySet(),
    val issued: Long = 0,
    val consumed: Long? = null,
    val previous: String? = null,
) {
    fun save(file: File) = savePrivate(file, Json.encodeToString(this))

    fun verify(revoked: Boolean) {
        val actual = checkedHead(chain, chain.substringBefore('\n'), owner, checkNotNull(peer), revoked)
        demand(actual == head, "INVALID_CHAIN")
    }
}

internal fun checkedHead(frame: String, genesis: String, owner: DevicePins, peer: DevicePins, revoked: Boolean): String {
    demand(frame.length <= 524416 && frame.count { it == '\n' } in 1..64, "INVALID_CHAIN")
    val parts = frame.split('\n')
    demand(parts.first() == genesis && genesis.length == 64, "INVALID_CHAIN")
    val ops = parts.drop(1)
    demand(ops.sumOf { it.length } <= 524288, "INVALID_CHAIN")
    val bytes = ops.map { hex ->
        demand(hex.length % 2 == 0 && hex.all { it in "0123456789abcdef" }, "INVALID_CHAIN")
        hex.hexToByteArray()
    }
    return runCatching { verifyDeviceChain(genesis, owner.core, peer.core, revoked, false, bytes) }
        .getOrElse { throw JoinDenied("INVALID_CHAIN") }
}

internal fun savePrivate(file: File, text: String) {
    val path = file.toPath()
    IrohSecretKeyStores.writeOwnerOnly(path, text, requireAtomicMove = true)
    if (AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(path.toAbsolutePath().parent)
}
