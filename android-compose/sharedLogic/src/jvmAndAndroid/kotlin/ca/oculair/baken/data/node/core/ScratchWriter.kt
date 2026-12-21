package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.node.core.cron.CronSession
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** One-shot test launch only. No flag or legacy directory can opt an existing backend in or out. */
internal class ScratchWriter(parent: File, val membership: File, private val identity: String) {
    private val constellation = membership.bufferedReader().use { it.readLine() }
    private val generation = CronSession(UUID.randomUUID().toString())
    private val bound = AtomicBoolean()
    private val spawned = AtomicBoolean()
    private val root = Files.createTempDirectory(parent.toPath(), "managed-").toFile().canonicalFile
    val backend = Files.createDirectory(root.resolve("backend").toPath()).toFile()
    val store = root.resolve("core")
    private val reservation = root.resolve("writer-v2")
    private val record = listOf(backend.path, constellation, identity).joinToString("\n")

    init {
        val id = Regex("[a-f0-9]{64}")
        require(id.matches(identity) && id.matches(checkNotNull(constellation)))
        Files.write(reservation.toPath(), record.encodeToByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC)
    }

    fun bind(directory: File, fence: CronPlacementFence) {
        verifyBackend(directory)
        check(bound.compareAndSet(false, true))
        fence.pin(generation)
    }

    fun verifyStore(directory: File, genesis: String) {
        check(directory.canonicalFile == store.resolve(identity) && genesis == constellation)
    }

    fun childEnvironment(directory: File): Map<String, String> {
        verifyBackend(directory)
        check(bound.get() && spawned.compareAndSet(false, true)) { "Scratch launch requires one owned child" }
        return mapOf("BAKEN_SCRATCH_CRON_SESSION" to generation.value)
    }

    fun verifyBackend(directory: File) {
        check(directory.canonicalFile == backend && backend.isDirectory && reservation.readText() == record)
    }
}
