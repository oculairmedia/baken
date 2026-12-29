package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.FilePairingInviteStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertIs

internal class ManagedPairingTest {
    @Test
    fun independentIssuerAndRunningHostShareOneTimeGrants(@TempDir dir: File) {
        val server = managedPairing(dir)
        val issuer = IrohPairingService(
            FilePairedPeerStore(dir.resolve("peers.json").toPath()),
            FilePairingInviteStore(dir.resolve("peers.json.invites.json").toPath()),
        )
        listOf("chat", "admin").forEachIndexed { index, role ->
            val grant = issuer.roles().getValue(role)
            val invite = issuer.createInvite(IrohPairingService.InviteRequest(role, capabilities = grant))
            assertIs<IrohPairingService.RedeemResult.Paired>(server.redeem(invite.secret, index.toString().repeat(64)))
            assertIs<IrohPairingService.RedeemResult.Rejected>(server.redeem(invite.secret, "a".repeat(64)))
        }
    }
}
