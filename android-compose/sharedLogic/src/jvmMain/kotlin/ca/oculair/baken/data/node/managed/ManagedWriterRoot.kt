package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.MANAGED_WRITER_RESERVATION
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.device.JournalPhase

import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.SYNC
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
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

    fun checkpointStore() = duringStartup { files.checkpointStore() }

    fun recordChild(child: Process) = duringStartup { files.recordChild(child) }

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
        files.verifyChildStopped()
        files.write(files.clean, files.storeIdentity())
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
                val phase = if (admission is ManagedHostAdmission) {
                    if (files.spec.mode == ManagedRootMode.REOPEN) files.requireReservation(record)
                    admission.verifyLocked(files.spec)
                } else null
                val recovered = files.begin(record, phase)
                return ManagedWriterRoot(files, lock, record, admission, rootKey, recovered).also { opened = true }
            } finally {
                if (!opened) channel.close()
            }
        }
    }
}

private class ManagedRootFiles(val spec: ManagedRootSpec, private val hostGenesis: String?) {
    val root: Path = spec.root.absoluteFile.toPath().normalize()
    private val backend = root.resolve("backend")
    private val reservation = root.resolve(MANAGED_WRITER_RESERVATION)
    private val owner = root.resolve("owner-v3")
    private val lock = root.resolve("owner.lock")
    val dirty: Path = root.resolve("open-v3")
    val clean: Path = root.resolve("ready-v3")

    fun prepare() {
        check(spec.identity.matches(ID) && root.toFile() == root.toFile().canonicalFile) { "Invalid managed root or identity" }
        if (spec.mode == ManagedRootMode.PROVISION) {
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PRIVATE))
            syncDirectory(root.parent)
        }
        check(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(root, NOFOLLOW_LINKS) == PRIVATE) {
            "Managed root must be a private directory"
        }
    }

    fun channel(): FileChannel = when (spec.mode) {
        ManagedRootMode.PROVISION -> FileChannel.open(lock, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        ManagedRootMode.REOPEN -> FileChannel.open(lock, WRITE, NOFOLLOW_LINKS)
    }

    fun record(expected: String? = null): String {
        if (hostGenesis != null) {
            check(hostGenesis.matches(ID) && spec.membership.bufferedReader().use { it.readLine() } == hostGenesis) {
                "Invalid managed genesis"
            }
            return "runtime-host-only-v1\n${backend}\n$hostGenesis\n${spec.identity}"
        }
        val bytes = read(spec.membership.toPath(), MAX_BOOTSTRAP)
        check(expected == null || bytes.contentEquals(expected.encodeToByteArray())) { "Managed enrollment changed" }
        val genesis = bytes.decodeToString().lineSequence().first()
        check(genesis.matches(ID)) { "Invalid managed enrollment" }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        return "runtime-host-v3\n${backend}\n$genesis\n${spec.identity}\n$digest"
    }

    fun readReservation(): String {
        val value = read(owner, MAX_RECORD).decodeToString()
        val v2 = read(reservation, MAX_RECORD).decodeToString()
        check(v2 == v2Record(value)) { "Managed reservation is missing or changed" }
        return value
    }

    fun requireReservation(record: String) {
        check(readReservation() == record) { "Managed version, identity or enrollment changed" }
    }

    private val recoveryStore = root.resolve("recovery-store-v1")
    private val recoveryChild = root.resolve("recovery-child-v1")

    fun begin(record: String, phase: JournalPhase?): Boolean {
        when (spec.mode) {
            ManagedRootMode.PROVISION -> {
                Files.createDirectory(backend, PosixFilePermissions.asFileAttribute(PRIVATE))
                write(reservation, v2Record(record))
                write(owner, record)
            }
            ManagedRootMode.REOPEN -> {
                requireReservation(record)
                if (!Files.notExists(dirty, NOFOLLOW_LINKS)) return recover(phase)
                check(read(clean, MAX_RECORD).decodeToString() == storeIdentity()) { "Managed store was replaced" }
            }
        }
        if (hostGenesis != null) {
            Files.deleteIfExists(recoveryChild)
            checkpointStore(allowAbsent = spec.mode == ManagedRootMode.PROVISION)
        }
        write(dirty, "open")
        sync()
        if (spec.mode == ManagedRootMode.REOPEN) {
            Files.delete(clean)
            sync()
        }
        return false
    }

    private fun recover(phase: JournalPhase?): Boolean {
        check(phase == JournalPhase.EMPTY || phase == JournalPhase.COMMITTED || phase == JournalPhase.RETIRED) {
            "Previous managed generation did not stop cleanly"
        }
        recoveryChildIdentity()?.verifyScope()
        val safe = runCatching {
            check(isOpen())
            verifyChildStopped()
            read(recoveryStore, MAX_RECORD).decodeToString() == recoveryIdentity(allowAbsent = true)
        }.getOrDefault(false)
        check(safe) { "Previous managed generation did not stop cleanly" }
        Files.deleteIfExists(clean)
        sync()
        return true
    }

    fun verifyChildStopped() {
        if (hostGenesis == null) return
        val stopped = runCatching {
            recoveryChildIdentity()?.isGone() != false
        }.getOrDefault(false)
        check(stopped) { "Previous managed generation did not stop cleanly" }
    }

    private fun recoveryChildIdentity(): ManagedChildIdentity? {
        if (Files.notExists(recoveryChild, NOFOLLOW_LINKS)) return null
        return runCatching { ManagedChildIdentity.parse(read(recoveryChild, MAX_RECORD).decodeToString()) }
            .getOrElse { error("Previous managed generation did not stop cleanly") }
    }

    fun recordChild(child: Process) {
        if (hostGenesis != null) replace(recoveryChild, ManagedChildIdentity.capture(child.pid()).encode())
    }

    fun checkpointStore(allowAbsent: Boolean = false) {
        if (hostGenesis != null) replace(recoveryStore, recoveryIdentity(allowAbsent))
    }

    private fun recoveryIdentity(allowAbsent: Boolean): String {
        val core = root.resolve("core")
        if (allowAbsent && Files.notExists(core, NOFOLLOW_LINKS)) {
            val bootstrap = read(spec.membership.toPath(), MAX_BOOTSTRAP)
            val digest = MessageDigest.getInstance("SHA-256").digest(bootstrap).toHexString()
            return "uninitialized\n${fileIdentity(backend, directory = true)}\n$digest"
        }
        return "initialized\n${storeIdentity()}"
    }

    private fun replace(path: Path, value: String) {
        val staging = path.resolveSibling("${path.fileName}.next")
        Files.deleteIfExists(staging)
        write(staging, value)
        Files.move(staging, path, ATOMIC_MOVE, REPLACE_EXISTING)
        sync()
    }

    fun rootIdentity(): String {
        check(root.toRealPath() == root) { "Managed root path changed" }
        return fileIdentity(root, directory = true)
    }

    fun storeIdentity(): String {
        val storage = root.resolve("core").resolve(spec.identity)
        check(Files.isDirectory(backend, NOFOLLOW_LINKS) && storage.toRealPath() == storage) { "Managed store is missing" }
        return listOf(fileIdentity(backend, directory = true), fileIdentity(storage.resolve("node.sqlite")),
            fileIdentity(storage.resolve("genesis-v1.txt"))).joinToString("\n")
    }

    fun write(path: Path, value: String) {
        Files.write(path, value.encodeToByteArray(), CREATE_NEW, SYNC, WRITE)
    }

    fun sync() = syncDirectory(root)

    fun isOpen(): Boolean = read(dirty, MAX_RECORD).decodeToString() == "open"

    private fun v2Record(v3: String) = v3.lineSequence().drop(1).take(3).joinToString("\n")

    private fun fileIdentity(path: Path, directory: Boolean = false): String {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(if (directory) attrs.isDirectory else attrs.isRegularFile && attrs.size() > 0) { "Managed store is missing" }
        return checkNotNull(attrs.fileKey()) { "Managed store has no stable file identity" }.toString()
    }

    private fun read(path: Path, max: Long): ByteArray {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isRegularFile && attrs.size() in 1..max) { "Invalid managed startup record" }
        return Files.readAllBytes(path)
    }

    private fun syncDirectory(path: Path) = FileChannel.open(path, READ).use { it.force(true) }

    private companion object {
        val ID = Regex("[a-f0-9]{64}")
        val PRIVATE = PosixFilePermissions.fromString("rwx------")
        const val MAX_BOOTSTRAP = 1024L * 1024
        const val MAX_RECORD = 16L * 1024
    }
}
