package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.InProcessNetwork
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Rust stores each accepted membership op at open and can ignore a bad op in a mixed batch.
 * Check the entire signed bootstrap in a disposable, in-process store first. This carrier has
 * no sockets or discovery and closes before the host binds its actual transport.
 */
internal class CoreMembershipBootstrap(
    private val options: NodeOptions,
    private val keys: IrohSecretKeyStore,
    private val requiresExecution: Boolean = false,
) {
    suspend fun start(host: CoreNodeHandle, nativeStart: suspend () -> String): String = withContext(Dispatchers.IO) {
        val expected = nodeIdOfSecretKey(keys.loadOrCreate())
        val genesis = verifyBootstrap(expected).first
        val file = CoreGenesisFile(File(options.dataDir))
        file.startWithGenesis(genesis, nativeStart, host::stop) { started ->
            require(started == expected) { "Unexpected host identity" }
            // The live log can already contain newer revocations than the supplied bootstrap.
            requireActiveMember(host, expected)
        }
    }

    internal suspend fun verifyBootstrap(expected: String): Pair<SignedMembershipOp, MembershipView> = coroutineScope {
        val scratch = Files.createTempDirectory("baken-membership-")
        try {
            val isolated = options.copy(
                backendDir = Files.createDirectory(scratch.resolve("backend")).toString(),
                dataDir = scratch.resolve("node").toString(),
                bindings = null,
            )
            val hooks = CorePlatformHooks(keys, PlatformSignals(emptyFlow(), emptyFlow()), this)
            InProcessNetwork().use { network ->
                UniffiCoreNode.create(isolated, Transport.InProcess(network), NoRuntimeHost(), hooks).use { probe ->
                    verifyProbe(probe, expected)
                }
            }
        } finally {
            // Windows may briefly retain the native SQLite handles during shutdown.
            withContext(NonCancellable) {
                withTimeoutOrNull(5.seconds) {
                    while (!scratch.toFile().deleteRecursively()) delay(50.milliseconds)
                }
            }
        }
    }

    private suspend fun verifyProbe(probe: CoreNodeHandle, expected: String): Pair<SignedMembershipOp, MembershipView> = try {
        require(probe.start() == expected)
        val view = requireActiveMember(probe, expected)
        acceptedGenesis(probe.membershipOps()) to view
    } finally {
        withContext(NonCancellable) { probe.stop() }
    }

    private suspend fun requireActiveMember(node: CoreNodeHandle, expected: String): MembershipView {
        val view = node.membership()
        require(view.constellation == options.constellation)
        val member = view.members.singleOrNull { it.nodeId == expected && it.status == MemberStatus.ACTIVE }
        requireNotNull(member) { "Core membership does not admit this host" }
        if (requiresExecution) require(member.capabilities.containsAll(listOf("node.execute", "store")))
        return view
    }

    private fun acceptedGenesis(accepted: List<SignedMembershipOp>): SignedMembershipOp {
        require(options.membershipOps.all { raw -> accepted.any { it.envelope.contentEquals(raw) } }) {
            "Core rejected a signed membership envelope"
        }
        return accepted.single { it.opId == options.constellation }
    }
}
