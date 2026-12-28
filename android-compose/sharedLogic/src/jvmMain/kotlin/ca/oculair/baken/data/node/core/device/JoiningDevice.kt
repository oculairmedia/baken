package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.node.core.enrollment.preStartBinding
import ca.oculair.baken.data.node.info.NodeCoreBinding
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json

internal class JoiningDevice private constructor(
    private val home: File,
    private val owner: DevicePins,
    private val genesis: String,
    override val pins: DevicePins,
) : DeviceJoinDesktop {
    private val receipt = home.resolve("membership")

    private fun keys(): ByteArray {
        val keys = readKeys(home.resolve("keys"))
        demand(identity(keys) == pins)
        return keys
    }

    private fun cursor(): DeviceJournal {
        keys()
        demand(receipt.isFile)
        val saved = Json.decodeFromString<DeviceJournal>(receipt.readText())
        demand(saved.peer == pins && saved.owner == owner && saved.chain.substringBefore('\n') == genesis)
        if (saved.chain != genesis) saved.verify(false)
        return saved
    }

    internal fun shellKey() = keys().copyOfRange(0, 32)

    override fun binding(authenticatedShell: String): NodeCoreBinding {
        demand(authenticatedShell == owner.shell)
        cursor()
        val bytes = keys()
        return preStartBinding(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
    }

    override fun accept(authenticatedShell: String, bootstrap: String) = synchronized(JoiningDevice::class.java) {
        demand(authenticatedShell == owner.shell)
        val prior = cursor()
        demand(prior.chain == genesis || prior.chain == bootstrap, "INVALID_CHAIN")
        val head = checkedHead(bootstrap, genesis, owner, pins, false)
        prior.copy(chain = bootstrap, head = head, phase = JournalPhase.COMMITTED).save(receipt)
    }

    internal fun hasCommittedReceipt(): Boolean = cursor().phase == JournalPhase.COMMITTED

    fun committed(expected: File): JoinedReceipt = synchronized(JoiningDevice::class.java) {
        demand(home.canonicalFile == expected.absoluteFile && !Files.isSymbolicLink(home.toPath()))
        val saved = cursor()
        demand(saved.phase == JournalPhase.COMMITTED && saved.chain != genesis)
        val bootstrap = home.resolve("bootstrap")
        savePrivate(bootstrap, saved.chain)
        JoinedReceipt(pins.core, owner.core, bootstrap, {
            runCatching { cursor() == saved && bootstrap.readText() == saved.chain }.getOrDefault(false)
        }) { keys().copyOfRange(32, 64) }
    }

    companion object {
        private fun identity(bytes: ByteArray) = DevicePins(
            nodeIdOfSecretKey(bytes.copyOfRange(0, 32)),
            nodeIdOfSecretKey(bytes.copyOfRange(32, 64)),
        )

        fun create(home: File, owner: DevicePins, genesis: String): JoiningDevice = synchronized(JoiningDevice::class.java) {
            demand(Files.isDirectory(home.toPath(), NOFOLLOW_LINKS))
            val lockPath = home.resolve(".create.lock").toPath()
            FileChannel.open(lockPath, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                (lock ?: throw JoinDenied("CONFLICT")).use { createLocked(home, owner, genesis) }
            }
        }

        private fun createLocked(home: File, owner: DevicePins, genesis: String): JoiningDevice {
            val keyFile = home.resolve("keys")
            val existing = Files.isRegularFile(keyFile.toPath(), NOFOLLOW_LINKS)
            val leftovers = creationLeftovers(home, existing)
            val path = home.toPath()
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            } else {
                IrohSecretKeyStores.restrictToOwnerAcl(path)
            }
            val keys = if (existing) readKeys(keyFile) else randomKey() + randomKey()
            val pins = identity(keys)
            pins.checkAgainst(owner)
            leftovers.forEach { Files.delete(it.toPath()) }
            if (!existing) savePrivate(keyFile, keys.toHexString())
            DeviceJournal(owner, genesis, genesis, peer = pins).save(home.resolve("membership"))
            return reopen(home, owner, genesis, pins)
        }

        private fun creationLeftovers(home: File, hasKeys: Boolean): List<File> {
            val files = home.listFiles() ?: throw JoinDenied("CONFLICT")
            val target = if (hasKeys) "membership" else "keys"
            val tempName = Regex("\\.$target\\.tmp-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
            val leftovers = files.filterNot { it.name == ".create.lock" || hasKeys && it.name == "keys" }
            demand(leftovers.all { tempName.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) })
            return leftovers
        }

        private fun readKeys(file: File): ByteArray {
            demand(file.length() == 128L)
            val text = file.readText()
            demand(text.length == 128 && text.all { it in "0123456789abcdef" })
            return text.hexToByteArray()
        }

        fun reopen(home: File, owner: DevicePins, genesis: String, pins: DevicePins): JoiningDevice =
            JoiningDevice(home, owner, genesis, pins).also { it.cursor() }
    }
}

internal class JoinedReceipt(
    val self: String,
    val host: String,
    val bootstrap: File,
    val current: () -> Boolean,
    private val load: () -> ByteArray,
) {
    fun key(): ByteArray {
        check(current())
        return load()
    }
}
