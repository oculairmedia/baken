package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.ScratchWriter

import java.io.File
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal enum class ManagedRootMode { PROVISION, REOPEN }

internal data class ManagedRootSpec(
    val root: File,
    val membership: File,
    val identity: String,
    val mode: ManagedRootMode,
    val member: ManagedPairMember,
)

internal sealed interface ManagedRootAdmission {
    fun <T : Any> acquire(spec: ManagedRootSpec, use: (String) -> T): T
    fun <T : Any> current(spec: ManagedRootSpec, use: (String) -> T): T
}

/** Owns one isolated process generation. Closing without a seal deliberately leaves the root dirty. */
internal class ManagedWriterRoot private constructor(
    private val files: ManagedRootFiles,
    private val lock: FileLock,
    private val record: String,
    private val admission: ManagedRootAdmission,
    private val rootKey: String,
    private val recovered: Boolean,
) : AutoCloseable {
    @Volatile private var handedOff = false
    @Volatile private var started = false

    @Synchronized
    fun handoff(): ScratchWriter = admission.current(files.spec) {
        check(!handedOff) { "Managed writer was already handed off" }
        verifyOwner()
        ScratchWriter.reserved(files.root.toFile(), files.spec.membership, files.spec.identity, ::verifyWriter)
            .also { handedOff = true }
    }

    @Synchronized
    fun <T : Any> duringStartup(use: () -> T): T = admission.current(files.spec) {
        verifyOwner()
        check(handedOff && !started) { "Managed handoff is unavailable" }
        use()
    }

    fun admitWork() = duringStartup { started = true }

    fun checkpointStore() = duringStartup { files.recovery.checkpointStore() }

    fun recordChild(child: Process) = duringStartup { files.recovery.recordChild(child) }

    fun reportRecovery() {
        if (recovered) System.err.println("Recovered previous managed host generation")
    }

    private fun verifyWriter() {
        // Before publication, the constructor already runs inside handoff's admission section.
        if (started || !handedOff) verifyOwner() else admission.current(files.spec) { verifyOwner() }
    }

    private fun verifyOwner() {
        check(lock.isValid && files.rootIdentity() == rootKey && files.isOpen()) { "Managed generation is unavailable" }
        check(files.readReservation() == record && files.record() == record) { "Managed reservation or enrollment changed" }
    }

    /** Call only after the native runtime has stopped and the owned process tree has exited. */
    fun sealStopped(child: ProcessHandle) {
        verifyOwner()
        check(started) { "Managed generation never accepted work" }
        check(!child.isAlive) { "Managed App Server is still running" }
        files.recovery.verifyChildStopped(sealing = true)
        val identity = files.storeIdentity()
        files.recovery.verifyStore(identity)
        files.write(files.clean, identity)
        Files.delete(files.dirty)
        files.sync()
    }

    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        lock.channel().close()
        closed = true
        localOwners.remove(files.root)
    }

    companion object {
        // On POSIX, closing a second descriptor can release this process's existing file lock.
        private val localOwners = ConcurrentHashMap.newKeySet<Path>()

        fun open(spec: ManagedRootSpec, admission: ManagedPairProvisioner.Admission): ManagedWriterRoot =
            openAdmitted(spec, admission)

        fun openHost(spec: ManagedRootSpec, admission: ManagedHostAdmission): ManagedWriterRoot =
            openAdmitted(spec, admission)

        private fun openAdmitted(spec: ManagedRootSpec, admission: ManagedRootAdmission): ManagedWriterRoot =
            admission.acquire(spec) { expected ->
                val files = ManagedRootFiles(spec, (admission as? ManagedHostAdmission)?.genesisId)
                val record = files.record(expected)
                files.prepare()
                check(localOwners.add(files.root)) { "Managed root already has a local owner" }
                runCatching { openLocked(files, record, admission) }.onFailure { localOwners.remove(files.root) }.getOrThrow()
            }

        private fun openLocked(files: ManagedRootFiles, record: String, admission: ManagedRootAdmission): ManagedWriterRoot {
            val channel = files.channel()
            var opened = false
            try {
                val lock = checkNotNull(channel.tryLock()) { "Managed root already has an owner" }
                val rootKey = files.rootIdentity()
                if (admission is ManagedHostAdmission) {
                    if (files.spec.mode == ManagedRootMode.REOPEN) files.requireReservation(record)
                    admission.verifyLocked(files.spec)
                }
                val recovered = files.begin(record)
                return ManagedWriterRoot(files, lock, record, admission, rootKey, recovered).also { opened = true }
            } finally {
                if (!opened) channel.close()
            }
        }
    }
}
