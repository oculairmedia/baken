package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.DiskHolderRecords
import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnJournal
import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.data.controller.node.iroh.replaceAtomically
import ca.oculair.baken.data.controller.node.iroh.servicecredentials.permitsJoinedGateway
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.RuntimeProfileFiles
import ca.oculair.baken.data.node.core.runtime.smallJsonObject
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject

internal class JoinedRoot private constructor(val path: Path, private val lock: FileLock) : AutoCloseable {
    internal val holderRecords by lazy { DiskHolderRecords(path.resolve("holder-records.jsonl")) }
    internal val holderTurns = JoinedTurnJournal(path)
    val owned get() = lock.isValid
    val home = path.resolve("home")
    val temp = path.resolve("temp")
    val backend = path.resolve("backend")
    val store = path.resolve("core")

    @Synchronized
    fun installGateway(url: String, key: String) {
        check(owned)
        require(permitsJoinedGateway(url))
        require(key.isNotBlank() && key.none { it == '\r' || it == '\n' || it == '\u0000' })
        // Created like every other entry of this root: the owner is set explicitly, also in an elevated session.
        val next = path.resolve(UUID.randomUUID().toString())
        try {
            writePrivate(next, "$url\n$key\n")
            replaceAtomically(next, path.resolve("gateway"))
        } finally {
            Files.deleteIfExists(next)
        }
    }

    @Synchronized
    fun updateProfiles(profiles: JoinedProfiles?) {
        check(owned)
        if (profiles == null) {
            Files.deleteIfExists(path.resolve(PROFILES))
        } else if (!profiles.matches(profileEnvironment())) {
            installProfiles(profiles.catalog, profiles.handles)
        }
    }

    /** Publish both files together. Already running nodes keep their generation until restart. */
    @Synchronized
    fun installProfiles(catalog: JsonObject, handles: Map<String, String>) {
        check(owned)
        require(catalog.keys.all { PROFILE_ID.matches(it) })
        val profiles = handles.map { (id, handle) ->
            require(id in catalog && HANDLE.matches(handle) && !handle.startsWith("profile/"))
            ModelProfileBinding("profile/$id", handle)
        }
        val generation = UUID.randomUUID().toString()
        val directory = path.resolve(generation)
        val owner = Files.getOwner(path)
        prepareEntry(directory, owner, directory = true, create = true)
        writePrivate(directory.resolve(RuntimeProfileFiles.CATALOG_FILE), RuntimeProfileFiles.catalogJson(catalog))
        writePrivate(directory.resolve(RuntimeProfileFiles.BINDINGS_FILE), RuntimeProfileFiles.bindingsJson(profiles))
        checkNotNull(smallJsonObject(directory.resolve(RuntimeProfileFiles.CATALOG_FILE).toFile()))
        checkNotNull(smallJsonObject(directory.resolve(RuntimeProfileFiles.BINDINGS_FILE).toFile()))
        val pointer = directory.resolve("current")
        writePrivate(pointer, generation)
        Files.move(pointer, path.resolve(PROFILES), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    internal fun createToken(token: String): Path {
        check(owned)
        return path.resolve(UUID.randomUUID().toString()).also { writePrivate(it, token) }
    }

    private fun writePrivate(file: Path, text: String) {
        prepareEntry(file, Files.getOwner(path), directory = false, create = true)
        Files.writeString(file, text, WRITE, NOFOLLOW_LINKS)
    }

    @Synchronized
    fun profileEnvironment(): Map<String, String> {
        check(owned)
        val pointer = path.resolve(PROFILES)
        if (Files.notExists(pointer, NOFOLLOW_LINKS)) return RuntimeProfileFiles.NONE
        val owner = Files.getOwner(path)
        verify(pointer, owner, directory = false)
        val directory = path.resolve(UUID.fromString(Files.readString(pointer)).toString())
        verify(directory, owner, directory = true)
        val catalog = directory.resolve(RuntimeProfileFiles.CATALOG_FILE)
        val bindings = directory.resolve(RuntimeProfileFiles.BINDINGS_FILE)
        verify(catalog, owner, directory = false)
        verify(bindings, owner, directory = false)
        return mapOf(
            RuntimeModelProfiles.CATALOG_ENV to catalog.toString(),
            RuntimeModelProfiles.BINDINGS_ENV to bindings.toString(),
        )
    }

    fun environment(): Map<String, String> {
        check(owned)
        val config = path.resolve("gateway")
        verify(config, Files.getOwner(path), directory = false)
        val lines = Files.readAllLines(config)
        require(lines.size == 2 && lines.last().isNotBlank() && lines.none { '\u0000' in it })
        require(permitsJoinedGateway(lines.first()))
        return mapOf(
            "OPENAI_BASE_URL" to lines.first(),
            "OPENAI_API_KEY" to lines.last(),
            "LMSTUDIO_BASE_URL" to lines.first(),
            "LMSTUDIO_API_KEY" to lines.last(),
            "HOME" to home.toString(),
            "USERPROFILE" to home.toString(),
        )
    }

    @Synchronized
    override fun close() {
        if (!owned) return
        lock.channel().close()
        owners.remove(path)
    }

    companion object {
        private const val PROFILES = "profiles-current"
        private val PROFILE_ID = Regex("[A-Za-z0-9_.-]+")
        private val HANDLE = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.:-]+(?:/[A-Za-z0-9_.:-]+)*")
        private val owners = ConcurrentHashMap.newKeySet<Path>()

        fun open(home: Path, create: Boolean): JoinedRoot {
            val parent = home.toRealPath()
            val root = parent.resolve(".baken-joined")
            val user = parent.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            check(owners.add(root)) { "Joined root is already locked" }
            return runCatching {
                prepare(root, user, create)
                val file = root.resolve("writer.lock")
                prepareEntry(file, user, directory = false, create = create)
                val channel = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)
                runCatching {
                    JoinedRoot(root, checkNotNull(channel.tryLock()) { "Joined root is already locked" })
                }.onFailure { channel.close() }.getOrThrow()
            }.onFailure { owners.remove(root) }.getOrThrow()
        }

        private fun prepare(root: Path, user: UserPrincipal, create: Boolean) {
            for (dir in listOf(root, root.resolve("backend"), root.resolve("core"), root.resolve("home"), root.resolve("temp"))) {
                prepareEntry(dir, user, directory = true, create = create)
            }
        }
    }
}

private val windows = System.getProperty("os.name").startsWith("Windows")

private fun prepareEntry(file: Path, user: UserPrincipal, directory: Boolean, create: Boolean) {
    if (create) {
        val attributes = permissions(user, directory)
        if (directory) Files.createDirectory(file, attributes) else Files.createFile(file, attributes)
        // Elevated Windows tokens can default to BUILTIN\Administrators. Never repair an existing entry.
        if (windows) Files.getFileAttributeView(file, AclFileAttributeView::class.java, NOFOLLOW_LINKS).setOwner(user)
    }
    verify(file, user, directory)
}

private fun permissions(user: UserPrincipal, directory: Boolean): FileAttribute<*> {
    if (!windows) return PosixFilePermissions.asFileAttribute(mode(directory))
    val entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
        .setPermissions(AclEntryPermission.entries.toSet())
        .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build()
    return object : FileAttribute<List<AclEntry>> {
        override fun name() = "acl:acl"
        override fun value() = listOf(entry)
    }
}

private fun mode(directory: Boolean): Set<PosixFilePermission> =
    PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------")

private fun verify(file: Path, user: UserPrincipal, directory: Boolean) {
    check(if (directory) Files.isDirectory(file, NOFOLLOW_LINKS) else Files.isRegularFile(file, NOFOLLOW_LINKS))
    check(file.toRealPath() == file) { "Managed path resolves elsewhere: $file" }
    check(Files.getOwner(file, NOFOLLOW_LINKS) == user) { "Set the owner of $file to ${user.name} before opening" }
    if (windows) {
        val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java, NOFOLLOW_LINKS).acl
        check(acl.isNotEmpty() && acl.all { it.principal() == user }) { "Restrict the ACL of $file to ${user.name}" }
    } else {
        check(mode(directory).containsAll(Files.getPosixFilePermissions(file, NOFOLLOW_LINKS)))
    }
}

internal fun verifyJoinedInput(file: Path) {
    val user = file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    verify(file, user, directory = false)
}
