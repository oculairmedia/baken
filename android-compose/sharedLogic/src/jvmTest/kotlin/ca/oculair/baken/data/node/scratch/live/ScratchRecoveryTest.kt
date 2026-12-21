package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.PairedPeerStore
import ca.oculair.baken.data.node.core.enrollment.DesktopEnrollment
import ca.oculair.baken.data.node.core.enrollment.preStartBinding
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.membership.EnrollmentResult
import computer.iroh.Connection
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

@EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
class ScratchRecoveryTest {
    @Test
    fun disconnectWithdrawsOnlyRoute() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            val accepted = slot.load()
            assertTrue(enrollment.permits(proof.coreNodeId))
            connection.close(0L, byteArrayOf())
            connection.closed()
            assertFalse(enrollment.permits(proof.coreNodeId))
            withTimeout(5.seconds) { while (withdrawals == 0) delay(10) }
            assertEquals(1, withdrawals)
            assertEquals(accepted, slot.load())
            assertNotNull(accepted.consent())
        }
    }

    @Test
    fun crashAfterPeerSave() = trial { connection, proof ->
        val interrupted = object : PairedPeerStore by peers {
            override fun save(peer: PairedPeer) {
                peers.save(peer)
                throw IOException("stop before receipt completion")
            }
        }
        open(interrupted).use { first ->
            val invite = assertNotNull(first.invite { true })
            assertFailsWith<IOException> { first.redeem(connection, invite.secret) }
        }
        val winner = peers.list().single()
        open().use { next ->
            assertEquals(EnrollmentResult.ACTIVE, next.resume(connection, proof))
            val accepted = slot.load()
            assertEquals(winner.nodeId, accepted.endpoint)
            assertEquals(winner.pairedAtMs, accepted.pairedAt)
            assertEquals(EnrollmentResult.ACTIVE, next.resume(connection, proof))
            assertEquals(accepted, slot.load())
            assertEquals(listOf(winner), peers.list())
            assertTrue(pairing.revoke(winner.nodeId))
            assertTrue(slot.load().retired)
            assertTrue(peers.list().isEmpty())
        }
    }

    @Test
    fun unrelatedAdminCannotClaimInvite() = trial { connection, proof ->
        val peer = PairedPeer(nodeIdOfSecretKey(desktop.shell), "Other", 1L, setOf(IrohPeerCapabilities.ADMIN_FULL))
        peers.save(peer)
        open().use { enrollment ->
            val invite = assertNotNull(enrollment.invite { true })
            assertFalse(enrollment.redeem(connection, invite.secret))
            assertNull(slot.load().consent())
            assertEquals(EnrollmentResult.RESTRICTED, enrollment.resume(connection, proof))
            assertEquals(invite.id, pairing.listInvites().single().id)
            assertEquals(peer, peers.list().single())
        }
    }

    @Test
    fun changedPinNeedsOwnerRecovery() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            signerAvailable = false
            assertEquals(EnrollmentResult.PENDING, enrollment.resume(connection, proof))
            assertEquals(EnrollmentResult.PENDING, enrollment.resume(connection, proof))
            val changed = preStartBinding(desktop.shell, desktop.clientKey)
            assertEquals(EnrollmentResult.CONFLICT, enrollment.resume(connection, changed))
            assertEquals(proof.coreNodeId, slot.load().core)
            assertNull(slot.load().add)
        }
    }

    @Test
    fun retryRetiredRevoke() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            signerAvailable = false
            assertTrue(pairing.revoke(peers.list().single().nodeId))
            assertFalse(enrollment.permits(proof.coreNodeId))
            assertEquals(1, withdrawals)
            assertTrue(slot.load().retired)
            assertNull(slot.load().revoke)
        }
        signerAvailable = true
        open().use { next ->
            assertEquals(EnrollmentResult.RESTRICTED, next.resume(connection, proof))
            val retired = slot.load()
            assertNotNull(retired.revoke)
            assertTrue(authority.verify(retired))
            assertEquals(EnrollmentResult.RESTRICTED, next.resume(connection, proof))
            assertEquals(retired, slot.load())
        }
    }

    private suspend fun ScratchEnrollment.approved(connection: Connection): DesktopEnrollment = open().also {
        val invite = assertNotNull(it.invite { true })
        assertTrue(it.redeem(connection, invite.secret))
    }

    private fun trial(test: suspend ScratchEnrollment.(Connection, NodeCoreBinding) -> Unit) = runBlocking {
        withTimeout(60.seconds) {
            ScratchPair().use { pair ->
                val target = pair.invitation.prepare()
                pair.invitation.session { pair.invitation.test(it, preStartBinding(pair.desktop.shell, target)) }
            }
        }
    }
}
