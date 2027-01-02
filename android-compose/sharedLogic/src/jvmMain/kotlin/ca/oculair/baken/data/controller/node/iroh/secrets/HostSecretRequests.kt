package ca.oculair.baken.data.controller.node.iroh.secrets

import ca.oculair.baken.data.controller.extras.HostExternalTool
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.secrets.AppServerAgentSecretsSource
import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.host.SecretItemScope
import ca.oculair.baken.data.secrets.journal.FileSecretRequestJournal
import ca.oculair.baken.data.secrets.keystore.AgentStoreKeystoreProvider
import ca.oculair.baken.data.transport.appserver.AppServerClient
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The secret request feature for a JVM host (`docs/reference/contracts/secret-request-v1.md`):
 * its six admin RPC routes and the `secret_request` tool agents call, or null when this host may
 * not offer them.
 *
 * A value a person types is stored in the App Server's own per-agent secret store, through
 * [client] — the wrapper's local connection to the App Server — so the requesting agent uses it as
 * `$NAME` in its commands ([AgentStoreKeystoreProvider]). Only [directory] is this host's: the
 * journal of open requests. It is created on first use with owner-only rights, so nobody sets a
 * property or a path beforehand. The feature stays limited to paired devices with full access:
 * [policy] must be [IrohAuthPolicy.PairedPeersOnly] (bearer-token and allowlist endpoints have
 * bootstrap sessions that can mint pairing invites, so they get nothing).
 */
fun hostSecretRequests(
    policy: IrohAuthPolicy,
    directory: Path,
    client: () -> AppServerClient?,
): HostSecretRequests? {
    if (!policy.admitsSecretRequests()) return null
    val journalDirectory = privateDirectory(directory) ?: return null
    val provider = AgentStoreKeystoreProvider(sourceOf(client))
    val storage = SecretRequestStorage(provider, FileSecretRequestJournal(journalDirectory.resolve(JOURNAL)))
    return SecretRequestFeature.forHost(policy, storage, SecretItemScope.PerAgent)?.let(::HostSecretRequests)
}

/**
 * The advertised secret request feature: [routes] to install on the node and [tools] to offer the
 * agents it serves. Both exist together or not at all.
 */
class HostSecretRequests internal constructor(feature: SecretRequestFeature) {
    /** The six admin RPC routes. */
    val routes: AdminRpcRoutes = feature.routes

    /** The `secret_request` tool, for the host's external tool registry. */
    val tools: List<HostExternalTool> = feature.hostTools
}

/**
 * The App Server secret store of one agent per slot, read and written over [client]'s
 * `secret_list` and `secret_apply`. A reconnect answers a fresh client, so a long-lived provider
 * never holds a dead connection.
 */
private fun sourceOf(client: () -> AppServerClient?): AgentSecretsSource = AppServerAgentSecretsSource(
    client = { requireNotNull(client()) { "The host is not connected to its App Server" } },
    requestId = { prefix -> "$prefix-${UUID.randomUUID()}" },
)

/** The journal's file name inside the host's directory. */
internal const val JOURNAL: String = "requests.json"

/** Owner-only on every file this directory holds. */
internal val OWNER_ONLY_DIRECTORY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")

/**
 * [directory] itself when it and every parent this call creates are directories only its owner can
 * enter, or null when that cannot be had. A directory that already exists is never re-permissioned:
 * a wider mode on it is somebody's decision, and a host that cannot hold a private journal must
 * offer no secret requests rather than fail open. Filesystems without POSIX permissions (Windows)
 * cannot be checked; there the directory is created and trusted, as everywhere else on that OS.
 */
internal fun privateDirectory(directory: Path): Path? {
    val target = directory.toAbsolutePath().normalize()
    if (Files.isDirectory(target, NOFOLLOW_LINKS)) return target.takeIf(::isOwnerOnly)
    return try {
        Files.createDirectories(target, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
        target.takeIf(::isOwnerOnly)
    } catch (noPosix: UnsupportedOperationException) {
        createWithoutPosix(target, noPosix)
    } catch (ignoredFailure: IOException) {
        null
    }
}

private fun createWithoutPosix(target: Path, noPosix: UnsupportedOperationException): Path? = try {
    Files.createDirectories(target)
    target.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }
} catch (ignoredFailure: IOException) {
    // A filesystem with neither POSIX modes nor a writable parent gets no journal.
    noPosix.addSuppressed(ignoredFailure)
    null
}

/** Whether [path] is a directory that only its owner may enter; a filesystem without POSIX modes cannot say. */
private fun isOwnerOnly(path: Path): Boolean = try {
    Files.isDirectory(path, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == OWNER_ONLY_DIRECTORY
} catch (ignoredFailure: UnsupportedOperationException) {
    false
} catch (ignoredFailure: SecurityException) {
    false
}
