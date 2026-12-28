package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.node.core.cron.CronSession
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal const val MANAGED_WRITER_RESERVATION = "writer-v2"

/** One generation of the isolated managed writer, bound to exactly one cron fence and child launch. */
internal class ScratchWriter private constructor(
    private val root: File,
    val membership: File,
    private val identity: String,
    private val verifyOwner: (() -> Unit)?,
) {
    constructor(parent: File, membership: File, identity: String) : this(
        Files.createTempDirectory(parent.toPath(), "managed-").toFile().canonicalFile, membership, identity, null,
    )
    private val constellation = membership.bufferedReader().use { it.readLine() }
    private val generation = CronSession(UUID.randomUUID().toString())
    private val bound = AtomicBoolean()
    private val spawned = AtomicBoolean()
    val backend: File = root.resolve("backend")
    val store = root.resolve("core")
    private val reservation = root.resolve(MANAGED_WRITER_RESERVATION)
    private val record = listOf(backend.path, constellation, identity).joinToString("\n")

    init {
        val id = Regex("[a-f0-9]{64}")
        require(id.matches(identity) && id.matches(checkNotNull(constellation)))
        if (verifyOwner == null) {
            Files.createDirectory(backend.toPath())
            Files.write(reservation.toPath(), record.encodeToByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC)
        } else {
            verifyBackend(backend)
        }
    }

    fun bind(directory: File, fence: CronPlacementFence) {
        verifyBackend(directory)
        check(bound.compareAndSet(false, true))
        fence.pin(generation)
    }

    fun verifyStore(directory: File, genesis: String) {
        verifyOwner?.invoke()
        check(directory.canonicalFile == store.resolve(identity) && genesis == constellation)
    }

    fun childEnvironment(directory: File): Map<String, String> {
        verifyBackend(directory)
        check(bound.get() && spawned.compareAndSet(false, true)) { "Scratch launch requires one owned child" }
        return sessionEnvironment()
    }

    fun joinedChildEnvironment(directory: File): Map<String, String> {
        verifyBackend(directory)
        check(verifyOwner != null && bound.get()) { "Joined launch requires a pinned owner" }
        return sessionEnvironment()
    }

    private fun sessionEnvironment() = mapOf("BAKEN_SCRATCH_CRON_SESSION" to generation.value)

    fun verifyBackend(directory: File) {
        verifyOwner?.invoke()
        check(directory.canonicalFile == backend && backend.isDirectory && reservation.readText() == record)
    }

    companion object {
        fun reserved(root: File, membership: File, identity: String, verifyOwner: () -> Unit): ScratchWriter =
            ScratchWriter(root, membership, identity, verifyOwner)
    }
}
