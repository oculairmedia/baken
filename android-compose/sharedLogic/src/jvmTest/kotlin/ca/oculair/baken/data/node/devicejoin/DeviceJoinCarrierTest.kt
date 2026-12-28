package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.withinDeviceJoinAttempt
import ca.oculair.baken.data.node.core.device.DeviceJoinHost
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JoinDenied
import ca.oculair.baken.data.node.core.device.JoinSessionOwner
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.info.NodeCoreBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class DeviceJoinCarrierTest {
    @Test
    fun newerResumeFencesOlderCompletion(): Unit = runTest {
        for (olderWasActive in listOf(false, true)) {
            val host = Host()
            val old = Channel(protocol = DEVICE_RESUME)
            val new = Channel(protocol = DEVICE_RESUME)
            val finishOld = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val binding = """{"core_node_id":"${proof.coreNodeId}","signature":"${proof.signature}"}"""
            old.receive = {
                if (old.sent.isEmpty()) {
                    if (!olderWasActive) withContext(NonCancellable) { finishOld.await() }
                    binding
                } else "received"
            }
            new.receive = { if (new.sent.isEmpty()) binding else "received" }
            val first = async {
                serveDeviceJoin(old, shell, null, deviceRights, host, { events += "old+" }, { events += "old-" })
            }
            runCurrent()
            val second = async {
                serveDeviceJoin(new, shell, null, deviceRights, host, { events += "new+" }, { events += "new-" })
            }
            runCurrent()
            assertTrue(old.closed.isCompleted)
            finishOld.complete(Unit)
            first.await()
            assertEquals(if (olderWasActive) listOf("old+", "old-", "new+") else listOf("new+"), events)
            new.close()
            second.await()
            assertEquals("new-", events.last())
        }
    }

    @Test
    fun dialAndHandshakeShareDeadline(): Unit = runTest {
        val wire = Channel(protocol = DEVICE_RESUME)
        wire.receive = {
            delay(20_000)
            null
        }
        val result = withinDeviceJoinAttempt {
            delay(20_000)
            serveDeviceJoin(wire, shell, null, deviceRights, Host())
        }
        assertTrue(wire.closed.isCompleted)
        assertEquals("PENDING", result)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test
    fun wrongPeerAndVersionDoNotConsumeOffer() = runTest {
        val member = Host()
        val wrong = Channel(peer = "wrong")
        assertEquals("CONFLICT", serveDeviceJoin(wrong, shell, 1, deviceRights, member))
        val version = Channel(protocol = "baken/device-join/2")
        assertEquals("UNSUPPORTED", serveDeviceJoin(version, shell, 1, deviceRights, member))
        assertTrue(wrong.closed.isCompleted && version.closed.isCompleted)
        assertFalse(member.consumed)
    }

    @Test
    fun cutAfterRedemptionResumesAndReportsDisconnect() = runTest {
        val member = Host()
        val first = Channel()
        member.cutBeforePin = true
        first.receive = { "secret ${proof.coreNodeId} ${proof.signature}" }
        assertEquals("PENDING", serveDeviceJoin(first, shell, 1, deviceRights, member))
        assertTrue(member.consumed)
        val resumed = Channel(protocol = DEVICE_RESUME)
        resumed.receive = {
            if (it == 0) null else if (resumed.sent.isEmpty()) {
                """{"core_node_id":"${proof.coreNodeId}","signature":"${proof.signature}"}"""
            } else "received"
        }
        var active = false
        val session = async {
            serveDeviceJoin(resumed, shell, null, deviceRights, member, onActive = { active = true }, onClose = { active = false })
        }
        runCurrent()
        assertTrue(active)
        resumed.close()
        assertEquals(DEVICE_DISCONNECTED, session.await())
        assertFalse(active)
        assertEquals(1, member.adds)
    }

    @Test
    fun thirtySecondBudgetDiscardsLateAnswer() = runTest {
        val member = Host()
        val wire = Channel()
        wire.receive = {
            withContext(NonCancellable) { wire.closed.await() }
            "secret ${proof.coreNodeId} ${proof.signature}"
        }
        val attempt = async { serveDeviceJoin(wire, shell, 1, deviceRights, member) }
        testScheduler.advanceTimeBy(29_999)
        assertFalse(attempt.isCompleted)
        testScheduler.advanceTimeBy(2)
        assertEquals("PENDING", attempt.await())
        assertFalse(member.consumed)
    }

    @Test
    fun reconnectWaitsAndOnlyStableSessionsResetBackoff() = runTest {
        val waits = mutableListOf<Long>()
        val durations = listOf(1L, 1L, 1L, 1L, 1L, 1L, 1L, 30_000L, 1L)
        var attempt = 0
        val result = retryPendingDeviceResume(testScheduler.timeSource, { ceiling ->
            waits += ceiling
            ceiling
        }) { active ->
            val duration = durations.getOrNull(attempt++)
            if (duration == null) {
                "RETIRED"
            } else {
                active()
                delay(duration)
                DEVICE_DISCONNECTED
            }
        }
        assertEquals("RETIRED", result)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 1000L, 2000L), waits)
        assertEquals(durations.sum() + waits.sum(), testScheduler.currentTime)
    }

    private class Channel(
        override val peer: String = shell,
        override val protocol: String = DEVICE_JOIN,
    ) : DeviceJoinChannel {
        val sent = mutableListOf<String>()
        val closed = CompletableDeferred<Unit>()
        var receive: suspend (Int) -> String? = { awaitCancellation() }
        override suspend fun readFrame(limit: Int) = receive(limit)
        override suspend fun writeFrame(text: String, limit: Int) { sent += text }
        override suspend fun finish() = Unit
        override suspend fun awaitClosed() = closed.await()
        override fun close() { closed.complete(Unit) }
    }

    private class Host : DeviceJoinHost {
        override val joinSessions = JoinSessionOwner()
        var consumed = false
        var adds = 0
        var cutBeforePin = false
        override fun offer(peer: DevicePins, approved: Boolean, rights: Set<String>) = 1L
        override fun secret(generation: Long, authenticatedShell: String) = "secret"
        override fun invalidateOffer(generation: Long, authenticatedShell: String) = Unit
        override fun redeem(generation: Long, authenticatedShell: String, secret: String) { consumed = true }
        override fun resumeGeneration(authenticatedShell: String) = 1L
        override fun pin(generation: Long, authenticatedShell: String, binding: NodeCoreBinding, rights: Set<String>) {
            if (cutBeforePin) {
                cutBeforePin = false
                throw JoinDenied("PENDING")
            }
        }
        override fun ensureAdd(generation: Long) { adds = 1 }
        override fun commit(generation: Long) = "c".repeat(64) + "\n01"
        override fun received(generation: Long, authenticatedShell: String, rights: Set<String>) = Unit
    }

    private companion object {
        val shell = "1".repeat(64)
        val proof = NodeCoreBinding("a".repeat(64), "b".repeat(128))
    }
}
