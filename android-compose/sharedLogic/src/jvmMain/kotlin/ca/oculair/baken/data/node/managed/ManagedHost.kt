package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.deviceCarrier
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.node.core.CoreGenesisFile
import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.data.controller.node.iroh.FilePairingInviteStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.device.JoinDenied
import kotlinx.coroutines.runBlocking

/**
 * Separate lifecycle: no Desktop grants writer authority to this host.
 *
 * After a crash, start it again with [ManagedHostSettings.reopen]. It recovers only when no process of the previous run is left, so run it
 * in its own cgroup v2 service or scope; if a survivor is reported, stop that service and try again. A root whose store
 * was never created finishes provisioning. A partly created store is refused, because nothing durable identifies it:
 * keep that root and restore it from a backup, or provision a new one elsewhere if it is known to hold no agent. Never
 * delete the dirty mark by hand.
 */
public suspend fun runManagedHost(
    scope: CoroutineScope,
    settings: ManagedHostSettings,
    runControl: suspend (suspend (String) -> String) -> Unit,
): Unit = coroutineScope {
    val dir = settings.dir
    val relay = settings.relay
    check(!EmbeddedNodePolicy.desktopExplicitlyOff(System.getProperty("baken.coreNode") ?: System.getenv("BAKEN_CORE_NODE")))
    check(!CoreSliceLaunch.fromSystem().requested)
    System.setProperty("uniffi.component.baken_core.libraryOverride", settings.library.absolutePath)
    val mode = if (settings.reopen) ManagedRootMode.REOPEN else ManagedRootMode.PROVISION
    prepareHostDirectory(dir, mode)
    val key = dir.resolve("shell.key")
    if (mode == ManagedRootMode.PROVISION) FileIrohSecretKeyStore(key.path).loadOrCreate().fill(0)
    val shell = nodeIdOfSecretKey(readManagedPairKey(key).loadOrCreate())
    val loadCoreKey = suspend { readManagedPairKey(key).forCoreEndpoint(true).loadOrCreate() }
    val core = nodeIdOfSecretKey(loadCoreKey())
    val genesis = loadManagedHostGenesis(dir, mode, loadCoreKey)
    val spec = ManagedRootSpec(dir.resolve("managed"), dir.resolve("genesis-v1.txt"), core, mode, ManagedPairMember.HOST)
    val admission = ManagedHostAdmission(spec, DevicePins(shell, core), genesis) {
        runBlocking(Dispatchers.IO) { loadCoreKey() }
    }
    ManagedWriterRoot.openHost(spec, admission).use { owner ->
        var profileBindings = emptyMap<String, String>()
        val runtime = TrialRuntime(scope, owner.handoff(), owner, settings.child, settings.entry, dir,
            stageManagedProfiles(spec.root, settings.child, settings.entry) { profileBindings = it },
            command = managedHostCommand(settings.child, settings.entry), hostOnly = true)
        val pairing = managedPairing(dir)
        val join = ManagedJoinService(this, deviceCarrier, dir.toPath())
        lateinit var generation: ca.oculair.baken.data.node.core.device.GenerationHost
        runManagedNode(runtime, settings.library, pairing, settings, join, control = { running, ticket ->
            val handle = running.startedHandle()
            val profiles = ManagedProfileControl(spec.root.toPath(), profileBindings,
                adopted = { agent -> runBlocking(Dispatchers.IO) { handle.localPlacements().any { it.agentId == agent.value } } },
                held = { runtime.writer.verifyBackend(runtime.writer.backend); true },
                busy = { runtime.turns.inFlight(it).isNotEmpty() || runtime.turns.serverBusy(it) })
            val jobs = ManagedTurnJobs(this)
            val commands = ManagedDeviceControl(
                generation, handle, profileControl = profiles, holderTurns = join.holderTurns, jobs = jobs,
                devicePath = join::devicePath, connection = {
                val addresses = awaitManagedIdentity(relay, ticket) {
                    running.peerText()?.takeIf { !relay || parsePeerAddress(it).relay != null }
                } ?: throw JoinDenied("no relay yet")
                listOf("shellPin=$shell", "corePin=$core", "genesis=${genesis.opId}",
                    "ticket=${addresses.first}", "coreAddress=${addresses.second}")
            })
            try { runControl(commands::answer) } finally { jobs.stop() }
        }) { running ->
            ManagedJoinMembership(ManagedJoinHandle(running.startedHandle()), DevicePins(shell, core), genesis.opId,
                signer = { runBlocking(Dispatchers.IO) { loadCoreKey() } }).openGenerationHost(spec.root)
                .also { generation = it }
        }
        ensureActive()
        owner.sealStopped(checkNotNull(runtime.child).toHandle())
    }
}

internal fun managedHostCommand(child: File, entry: File) =
    listOf(if (child.isAbsolute || child.parent != null) child.absolutePath else child.path, entry.absolutePath)

private fun loadManagedHostGenesis(dir: File, mode: ManagedRootMode, loadCoreKey: suspend () -> ByteArray) =
    CoreGenesisFile(dir).loadOrCreate {
        check(mode == ManagedRootMode.PROVISION) { "Missing managed host genesis" }
        val seed = runBlocking(Dispatchers.IO) { loadCoreKey() }
        try {
            signGenesisOp(seed, GenesisRequest(null, null, ByteArray(16).also(SecureRandom()::nextBytes), 0uL))
        } finally {
            seed.fill(0)
        }
    }

private fun prepareHostDirectory(dir: File, mode: ManagedRootMode) {
    val permissions = PosixFilePermissions.fromString("rwx------")
    val path = dir.toPath()
    check(dir.isAbsolute && dir == dir.canonicalFile) { "Invalid managed host directory" }
    if (mode == ManagedRootMode.PROVISION) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(permissions))
    check(Files.isDirectory(path, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == permissions) {
        "Managed host directory must be private"
    }
}

internal suspend fun awaitManagedIdentity(
    relay: Boolean, ticket: () -> String?, core: suspend () -> String?,
): Pair<String, String>? {
    suspend fun read(): Pair<String, String>? {
        val shell = ticket() ?: return null
        val address = core() ?: return null
        return shell to address
    }
    if (!relay) return read()
    return withTimeoutOrNull(15_000) {
        var addresses = read()
        while (addresses == null) {
            delay(100)
            addresses = read()
        }
        addresses
    }
}

internal fun managedPairing(dir: File) = IrohPairingService(
    FilePairedPeerStore(dir.resolve("peers.json").toPath()),
    FilePairingInviteStore(dir.resolve("peers.json.invites.json").toPath()),
)
