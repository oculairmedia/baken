package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.MANAGED_WRITER_RESERVATION

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.SYNC
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

internal class ManagedRootFiles(val spec: ManagedRootSpec, private val hostGenesis: String?) {
    val root: Path = spec.root.absoluteFile.toPath().normalize()
    val backend = root.resolve("backend")
    private val reservation = root.resolve(MANAGED_WRITER_RESERVATION)
    private val owner = root.resolve("owner-v3")
    private val lock = root.resolve("owner.lock")
    val dirty: Path = root.resolve("open-v3")
    val clean: Path = root.resolve("ready-v3")

    fun prepare() {
        check(spec.identity.matches(ID) && root.toFile() == root.toFile().canonicalFile) { "Invalid managed root or identity" }
        if (spec.mode == ManagedRootMode.PROVISION) {
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PRIVATE))
            forceManagedDirectory(root.parent)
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

    val recovery = ManagedRootRecovery(this, hostGenesis != null)

    fun begin(record: String): Boolean {
        when (spec.mode) {
            ManagedRootMode.PROVISION -> {
                Files.createDirectory(backend, PosixFilePermissions.asFileAttribute(PRIVATE))
                write(reservation, v2Record(record))
                write(owner, record)
            }
            ManagedRootMode.REOPEN -> {
                requireReservation(record)
                if (!Files.notExists(dirty, NOFOLLOW_LINKS)) return recovery.recover()
                check(read(clean, MAX_RECORD).decodeToString() == storeIdentity()) { "Managed store was replaced" }
            }
        }
        recovery.checkpointStart()
        write(dirty, "open")
        sync()
        if (spec.mode == ManagedRootMode.REOPEN) {
            Files.delete(clean)
            sync()
        }
        return false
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

    fun sync() = forceManagedDirectory(root)

    fun isOpen(): Boolean = read(dirty, MAX_RECORD).decodeToString() == "open"

    private fun v2Record(v3: String) = v3.lineSequence().drop(1).take(3).joinToString("\n")

    fun fileIdentity(path: Path, directory: Boolean = false): String {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(if (directory) attrs.isDirectory else attrs.isRegularFile && attrs.size() > 0) { "Managed store is missing" }
        return checkNotNull(attrs.fileKey()) { "Managed store has no stable file identity" }.toString()
    }

    fun read(path: Path, max: Long): ByteArray {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isRegularFile && attrs.size() in 1..max) { "Invalid managed startup record" }
        return Files.readAllBytes(path)
    }

    private companion object {
        val ID = Regex("[a-f0-9]{64}")
        val PRIVATE = PosixFilePermissions.fromString("rwx------")
        const val MAX_BOOTSTRAP = 1024L * 1024
        const val MAX_RECORD = 16L * 1024
    }
}

private fun forceManagedDirectory(path: Path) = FileChannel.open(path, READ).use { it.force(true) }
