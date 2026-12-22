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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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
            withTimeout(5.seconds) { while (withdrawals == 0) delay(10) }
            assertEquals(1, withdrawals)
            assertFalse(enrollment.permits(proof.coreNodeId))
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

    @Test
    fun preCommitPermissionCannotWithdrawNewRoute() = trial { connection, proof ->
        approved(connection).close()
        val paused = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val store = object : PairedPeerStore by peers {
            override fun get(nodeId: String): PairedPeer? {
                if (first.compareAndSet(true, false)) {
                    paused.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return peers.get(nodeId)
            }
        }
        open(store).use { enrollment ->
            coroutineScope {
                val probe = async(Dispatchers.IO) { enrollment.permits(proof.coreNodeId) }
                paused.await()
                val admission = async { enrollment.resume(connection, proof) }
                // A probe with a pre-commit snapshot must finish before activation can publish its route.
                val early = try {
                    withTimeoutOrNull(2.seconds) { admission.await() }
                } finally {
                    release.countDown()
                }
                assertFalse(probe.await())
                assertEquals(EnrollmentResult.ACTIVE, admission.await())
                assertEquals(0, withdrawals)
                assertTrue(enrollment.permits(proof.coreNodeId))
                assertNull(early)
            }
        }
    }

    @Test
    fun recoverFailedRetirementWriteAfterRestart() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            val receipt = slot.load()
            // Fail the receipt update after the real file store has removed the peer.
            val lock = desktop.dir.parentFile.resolve("receipt.json.lock")
            check(lock.delete() && lock.mkdir())
            try {
                assertTrue(pairing.revoke(assertNotNull(receipt.endpoint)))
                assertTrue(peers.list().isEmpty())
                assertEquals(1, withdrawals)
                assertEquals(receipt, slot.load())
            } finally {
                check(lock.delete())
            }
        }
        signerAvailable = false
        open().use { next ->
            assertEquals(EnrollmentResult.RESTRICTED, next.resume(connection, proof))
            assertTrue(slot.load().retired)
            assertNull(slot.load().revoke)
            signerAvailable = true
            assertEquals(EnrollmentResult.RESTRICTED, next.resume(connection, proof))
            val retired = slot.load()
            assertNotNull(retired.revoke)
            assertTrue(authority.verify(retired))
            assertFalse(next.permits(proof.coreNodeId))
            assertEquals(retired, slot.load())
        }
    }

    @Test
    fun permissionRecoversRemovalWithoutCallback() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            val winner = peers.list().single()
            val other = winner.copy(nodeId = nodeIdOfSecretKey(desktop.clientKey))
            peers.save(other)
            assertTrue(pairing.revoke(other.nodeId))
            assertTrue(enrollment.permits(proof.coreNodeId))
            peers.save(other)
            assertTrue(peers.remove(winner.nodeId))
            assertFalse(enrollment.permits(proof.coreNodeId))
            assertEquals(1, withdrawals)
            val retired = slot.load()
            assertTrue(retired.retired)
            assertNotNull(retired.revoke)
            assertTrue(authority.verify(retired))
            assertEquals(listOf(other), peers.list())
            peers.save(winner)
            assertEquals(EnrollmentResult.RESTRICTED, enrollment.resume(connection, proof))
            assertEquals(retired, slot.load())
        }
    }

    @Test
    fun unavailablePeerFileIsNotRemoval() = trial { connection, proof ->
        approved(connection).use { enrollment ->
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            val accepted = slot.load()
            val file = desktop.dir.parentFile.resolve("peers.json")
            val backup = desktop.dir.parentFile.resolve("peers.backup")
            check(file.renameTo(backup))
            try {
                assertFalse(enrollment.permits(proof.coreNodeId))
                assertEquals(EnrollmentResult.RESTRICTED, enrollment.resume(connection, proof))
                file.writeText("")
                assertEquals(EnrollmentResult.RESTRICTED, enrollment.resume(connection, proof))
                file.writeText("[")
                assertFalse(enrollment.permits(proof.coreNodeId))
                assertEquals(EnrollmentResult.RESTRICTED, enrollment.resume(connection, proof))
                assertEquals(accepted, slot.load())
            } finally {
                check(backup.renameTo(file))
            }
            assertEquals(EnrollmentResult.ACTIVE, enrollment.resume(connection, proof))
            assertEquals(accepted, slot.load())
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
