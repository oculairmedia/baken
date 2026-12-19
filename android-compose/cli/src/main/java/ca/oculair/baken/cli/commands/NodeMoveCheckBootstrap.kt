package ca.oculair.baken.cli.commands.movecheck

import com.github.ajalt.clikt.core.CliktCommand
import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.node.core.toShareText
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Provision two new throwaway hosts and a separate paired client for each. No existing identity is accepted. */
internal class PrepareMoveCheck : CliktCommand(name = "prepare-move-check") {
    override fun run() {
        val root = File(checkNotNull(System.getenv("BAKEN_MOVE_CHECK_ROOT")))
        check(root.isDirectory && root.list()?.isEmpty() == true)
        val first = fresh(root.resolve("a"), SHELL_A, CORE_A)
        val second = fresh(root.resolve("b"), SHELL_B, CORE_B)
        val genesis = signGenesisOp(
            first,
            GenesisRequest("A", "scratch", ByteArray(16).also(SecureRandom()::nextBytes), 0uL),
        )
        val add = signAddMemberOp(
            first,
            AddMemberRequest(
                genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(second), MemberPreset.AlwaysOnLinux, "B", 1uL,
            ),
        )
        root.resolve("membership").writeText(
            listOf(genesis.opId, genesis.envelope.toHexString(), add.envelope.toHexString()).joinToString("\n"),
        )
    }

    private fun fresh(dir: File, shellPort: Int, corePort: Int): ByteArray {
        Files.createDirectory(dir.toPath())
        val shell = IrohSecretKeyStores.loadOrCreateFile(dir.resolve("shell.key").path)
        val client = IrohSecretKeyStores.loadOrCreateFile(dir.resolve("client.key").path)
        FilePairedPeerStore(dir.resolve("paired.json").toPath()).save(
            PairedPeer(
                nodeIdOfSecretKey(client), "move-check", 0L, capabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
            ),
        )
        // Independently reproduce the host's domain separation to check the published identity.
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(shell, mac.algorithm))
        val core = mac.doFinal("baken core node key v1".encodeToByteArray())
        dir.resolve("shell.peer").writeText(peer(shell, shellPort))
        dir.resolve("core.peer").writeText(peer(core, corePort))
        dir.resolve("shell.port").writeText(shellPort.toString())
        dir.resolve("core.port").writeText(corePort.toString())
        return core
    }

    companion object {
        private const val SHELL_A = 44601
        private const val SHELL_B = 44602
        private const val CORE_A = 44603
        private const val CORE_B = 44604

        private fun peer(seed: ByteArray, port: Int): String =
            PeerAddress(nodeIdOfSecretKey(seed), listOf("127.0.0.1:$port"), null).toShareText()

        /** Pin both CI dials to the identities and exact loopback routes provisioned above. */
        fun requireScratchHosts(root: File, first: String, second: String) {
            require(first == peer(root.resolve("a/shell.key").readBytes(), SHELL_A))
            require(second == peer(root.resolve("b/shell.key").readBytes(), SHELL_B))
        }
    }
}
