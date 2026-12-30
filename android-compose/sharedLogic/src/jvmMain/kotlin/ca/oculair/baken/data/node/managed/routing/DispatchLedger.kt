package ca.oculair.baken.data.node.managed.routing

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.core.CoreNodeId
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class DispatchPin(val shell: String, val epoch: ULong, val claimant: String, val created: Long) {
    fun target() = HolderRoute.Remote(shell, epoch, CoreNodeId(claimant))
}

/** Owned by the dispatcher lock. Force spent hashes before unlinking their pins. */
internal class DispatchLedger(private val root: Path?) {
    private val spent = mutableSetOf<ByteBuffer>()
    private val active = mutableMapOf<String, DispatchPin>()
    private val expiry = java.util.PriorityQueue<Pair<String, Long>>(compareBy { it.second })

    init {
        root?.let { directory ->
            val file = directory.resolve("dispatch.spent")
            if (!Files.notExists(file)) {
                val bytes = Files.readAllBytes(file)
                for (pos in 0..(bytes.size - HASH_SIZE) step HASH_SIZE) {
                    spent.add(ByteBuffer.wrap(bytes, pos, HASH_SIZE).slice())
                }
            }
            Files.newDirectoryStream(directory, "*.dispatch-pin").use { files ->
                for (path in files) {
                    val id = path.fileName.toString().removeSuffix(".dispatch-pin")
                    remember(id, Json.decodeFromString(Files.readString(path)))
                }
            }
        }
    }

    private fun remember(id: String, pin: DispatchPin) {
        active[id] = pin
        expiry.add(id to pin.created)
    }

    fun expire(now: Long) {
        while (expiry.isNotEmpty() && expiry.peek().second <= now - DAY) {
            val (id, created) = expiry.peek()
            if (active[id]?.created == created) finish(RequestId(id))
            expiry.remove()
        }
    }

    fun pin(id: RequestId, target: HolderRoute.Remote, created: Long) {
        val pin = DispatchPin(target.shell, target.epoch, target.claimant.hex, created)
        root?.let { AtomicJsonFile.write(it.resolve("${id.value}.dispatch-pin"), Json.encodeToString(pin), requireAtomic = true) }
        remember(id.value, pin)
    }

    fun pending(id: RequestId) = active[id.value]
    fun isSpent(id: RequestId) = digest(id) in spent

    fun finish(id: RequestId) {
        val hash = digest(id)
        if (hash !in spent) {
            root?.let { append(it.resolve("dispatch.spent"), hash.duplicate()) }
            spent.add(hash)
        }
        forget(id)
    }

    fun forget(id: RequestId) {
        root?.let { Files.deleteIfExists(it.resolve("${id.value}.dispatch-pin")) }
        active.remove(id.value)
    }

    private fun append(file: Path, buffer: ByteBuffer) {
        FileChannel.open(file, CREATE, WRITE).use { channel ->
            channel.position(channel.size() / HASH_SIZE * HASH_SIZE)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        if (AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(file.parent)
    }

    private fun digest(id: RequestId) = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(id.value.encodeToByteArray()))

    private companion object {
        const val HASH_SIZE = 32
        const val DAY = 86_400_000L
    }
}
