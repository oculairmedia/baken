package ca.oculair.baken.data.controller.node.iroh.secrets

import ca.oculair.baken.data.controller.extras.HostExternalTool
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.secrets.host.SecretItemScope
import ca.oculair.baken.data.secrets.journal.FileSecretRequestJournal
import ca.oculair.baken.plugin.keystore.HealthStatus
import ca.oculair.baken.plugin.keystore.KeystoreCapability
import ca.oculair.baken.plugin.keystore.KeystoreDescriptor
import ca.oculair.baken.plugin.keystore.KeystoreError
import ca.oculair.baken.plugin.keystore.KeystoreHealth
import ca.oculair.baken.plugin.keystore.KeystoreProvider
import ca.oculair.baken.plugin.keystore.KeystoreProviderId
import ca.oculair.baken.plugin.keystore.KeystoreResult
import ca.oculair.baken.plugin.keystore.KeystoreSpi
import ca.oculair.baken.plugin.keystore.PutOptions
import ca.oculair.baken.plugin.keystore.RefProblem
import ca.oculair.baken.plugin.keystore.SecretListing
import ca.oculair.baken.plugin.keystore.SecretRef
import ca.oculair.baken.plugin.keystore.SecretScope
import ca.oculair.baken.plugin.keystore.SecretValue
import ca.oculair.baken.plugin.keystore.WriteMode
import ca.oculair.baken.plugin.keystore.SecretField
import ca.oculair.baken.plugin.keystore.SecretPath
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/** Opt in with a dedicated, pre-created 0700 directory on a trusted local POSIX volume, one wrapper per directory. */
fun hostSecretRequests(policy: IrohAuthPolicy, directory: String?): Pair<AdminRpcRoutes, List<HostExternalTool>>? {
    if (!policy.admitsSecretRequests() || directory.isNullOrBlank()) return null
    val root = Path.of(directory)
    if (!root.isAbsolute || !Files.isDirectory(root, NOFOLLOW_LINKS)) return null
    val privateRoot = runCatching {
        Files.getPosixFilePermissions(root, NOFOLLOW_LINKS) == PosixFilePermissions.fromString("rwx------") &&
            Files.getOwner(root, NOFOLLOW_LINKS).name == System.getProperty("user.name")
    }.getOrDefault(false)
    if (!privateRoot) return null
    val storage = SecretRequestStorage(OwnerFiles(root), FileSecretRequestJournal(root.resolve("requests.json")))
    val feature = SecretRequestFeature.forHost(policy, storage, SecretItemScope.PerAgent) ?: return null
    return feature.routes to feature.hostTools
}

/** One opaque filename per item/field. Never interpret caller-controlled names as filesystem paths. */
internal class OwnerFiles(private val root: Path) : KeystoreProvider {
    private val descriptor = KeystoreDescriptor(KeystoreProviderId("baken.files"), KeystoreCapability.entries.toSet(), false)
    private val permissions = PosixFilePermissions.fromString("rw-------")

    override fun describe() = descriptor
    override suspend fun health() = KeystoreHealth(HealthStatus.READY)

    override suspend fun get(ref: SecretRef): KeystoreResult<SecretValue> = guarded(ref) {
        val path = file(ref)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return@guarded missing(ref)
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(path) == permissions)
        val bytes = Files.readAllBytes(path)
        try {
            KeystoreResult.Success(SecretValue.ofBytes(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun put(ref: SecretRef, value: SecretValue, options: PutOptions): KeystoreResult<Unit> = guarded(ref) {
        value.valueProblem?.let { return@guarded KeystoreResult.Failure(KeystoreError.InvalidValue(it)) }
        val path = file(ref)
        val exists = Files.exists(path, NOFOLLOW_LINKS)
        when {
            exists && options.mode == WriteMode.CREATE -> KeystoreResult.Failure(KeystoreError.Conflict(ref))
            !exists && options.mode == WriteMode.REPLACE -> missing(ref)
            else -> publish(path, value, options.mode)
        }
    }

    private fun publish(path: Path, value: SecretValue, mode: WriteMode): KeystoreResult<Unit> {
        val temp = Files.createTempFile(root, "write-", null, PosixFilePermissions.asFileAttribute(permissions))
        try {
            value.revealSecretBytes { Files.write(temp, it) }
            if (mode == WriteMode.CREATE) Files.createLink(path, temp) else Files.move(temp, path, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
        return KeystoreResult.Done
    }

    override suspend fun list(scope: SecretScope): KeystoreResult<SecretListing> = guarded(null) {
        scope.problemFor(descriptor.id)?.let { return@guarded KeystoreResult.Failure(KeystoreError.InvalidRef(it)) }
        val items = entries().map { it.item }.filter(scope::contains).distinct().sortedBy { it.path.value }
        KeystoreResult.Success(SecretListing(items.take(KeystoreSpi.MAX_LIST_ENTRIES), items.size > KeystoreSpi.MAX_LIST_ENTRIES))
    }

    override suspend fun delete(ref: SecretRef): KeystoreResult<Unit> = guarded(ref) {
        if (ref.field != null) return@guarded KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.FIELD_NOT_ALLOWED))
        val matches = entries().filter { it.item == ref }
        matches.forEach { Files.delete(file(it)) }
        if (matches.isEmpty()) missing(ref) else KeystoreResult.Done
    }

    private fun entries() = Files.newDirectoryStream(root, "slot.*").use { files ->
        files.map { path ->
            val parts = path.fileName.toString().split('.')
            val field = parts.last().takeIf { it.isNotEmpty() }?.let { SecretField(decode(it)) }
            SecretRef(descriptor.id, SecretPath(decode(parts[1])), field).also { check(it.isWellFormed && file(it) == path) }
        }
    }

    private fun file(ref: SecretRef) = root.resolve("slot.${encode(ref.path.value)}.${encode(ref.field?.value.orEmpty())}")
    private fun encode(name: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(name.encodeToByteArray())
    private fun decode(name: String) = Base64.getUrlDecoder().decode(name).decodeToString()
    private fun missing(ref: SecretRef) = KeystoreResult.Failure(KeystoreError.NotFound(ref))

    private fun <T> guarded(ref: SecretRef?, block: () -> KeystoreResult<T>): KeystoreResult<T> = synchronized(this) {
        val problem = ref?.problemFor(descriptor.id)
        if (problem != null) KeystoreResult.Failure(KeystoreError.InvalidRef(problem))
        else runCatching(block).getOrElse { KeystoreResult.Failure(KeystoreError.Internal()) }
    }
}
