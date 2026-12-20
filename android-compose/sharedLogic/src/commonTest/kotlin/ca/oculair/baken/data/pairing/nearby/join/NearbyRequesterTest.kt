package ca.oculair.baken.data.pairing.nearby.join

import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFixtures.host
import ca.oculair.baken.data.pairing.join.JoinFixtures.otherHost
import ca.oculair.baken.data.pairing.join.JoinFixtures.request
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.NearbyJoinWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NearbyRequesterTest {
    @Test
    fun validWelcomeExposesComparisonBeforeAdmissionPersists() = runTest {
        val channel = FakeChannel(host)
        val saved = mutableListOf<PairedHost>()
        val requester = requester(channel, PairedHostStore { saved += it })
        channel.inbound += ack("000102030405060708090a0b0c0d0e0f")
        channel.inbound += welcome(request.nonce.text, hostNonce.text)
        channel.inbound += JoinFrame.encode(JoinFrame.Admitted())

        val joining = async { requester.request(host, JoinAccess.CHAT) }
        val comparing = requester.state.first { it is NearbyRequesterState.Comparing } as NearbyRequesterState.Comparing
        assertTrue(saved.isEmpty(), "even an immediate admission cannot save an unverified LAN host")
        requester.confirmCode(comparing.code)
        joining.await()

        assertEquals(NearbyRequesterState.Admitted(host), requester.state.value)
        assertEquals(listOf(PairedHost(host.hex, host.hex)), saved)
        assertTrue(channel.sent.isNotEmpty())
    }

    @Test
    fun theAdmittedGrantTheHostReportsReachesTheNewDevice() = runTest {
        val channel = FakeChannel(host)
        val requester = requester(channel, PairedHostStore { })
        channel.inbound += ack("000102030405060708090a0b0c0d0e0f")
        channel.inbound += welcome(request.nonce.text, hostNonce.text)
        channel.inbound += JoinFrame.encode(JoinFrame.Admitted("chat", listOf("a1")))

        val joining = async { requester.request(host, JoinAccess.CHAT) }
        val comparing = requester.state.first { it is NearbyRequesterState.Comparing } as NearbyRequesterState.Comparing
        requester.confirmCode(comparing.code)
        joining.await()

        assertEquals(NearbyRequesterState.Admitted(host, AdmittedGrant(JoinAccess.CHAT, setOf("a1"))), requester.state.value)
    }

    @Test
    fun admissionBeforeWelcomeIsProtocolFailure() = runTest {
        val channel = FakeChannel(host)
        var saved = false
        val requester = requester(channel, PairedHostStore { saved = true })
        channel.inbound += ack("000102030405060708090a0b0c0d0e0f")
        channel.inbound += JoinFrame.encode(JoinFrame.Admitted())

        requester.request(host, JoinAccess.CHAT)

        assertEquals(NearbyRequesterState.Failed(host, NearbyRequesterState.Failure.PROTOCOL), requester.state.value)
        assertTrue(!saved)
    }

    @Test
    fun malformedWrongNonceAndDuplicateWelcomeNeverPersist() = runTest {
        val cases = listOf(
            "not-json",
            welcome(request.nonce.text, "bad"),
            welcome(checkNotNull(ca.oculair.baken.data.pairing.join.JoinNonce.of(ByteArray(16) { 8 })).text, hostNonce.text),
        )
        cases.forEach { frame ->
            val channel = FakeChannel(host)
            var saved = false
            val requester = requester(channel, PairedHostStore { saved = true })
            channel.inbound += ack("000102030405060708090a0b0c0d0e0f")
            channel.inbound += frame
            requester.request(host, JoinAccess.CHAT)
            assertEquals(NearbyRequesterState.Failed(host, NearbyRequesterState.Failure.PROTOCOL), requester.state.value)
            assertTrue(!saved)
        }

        val duplicate = FakeChannel(host)
        var saved = false
        val requester = requester(duplicate, PairedHostStore { saved = true })
        duplicate.inbound += ack("000102030405060708090a0b0c0d0e0f")
        duplicate.inbound += welcome(request.nonce.text, hostNonce.text)
        duplicate.inbound += welcome(request.nonce.text, hostNonce.text)
        requester.request(host, JoinAccess.CHAT)
        assertEquals(NearbyRequesterState.Failed(host, NearbyRequesterState.Failure.PROTOCOL), requester.state.value)
        assertTrue(!saved)
    }

    @Test
    fun forgedTransportIdentityNeverSendsOrPersists() = runTest {
        val channel = FakeChannel(otherHost)
        var saved = false
        val requester = requester(channel, PairedHostStore { saved = true })

        requester.request(host, JoinAccess.CHAT)

        assertEquals(NearbyRequesterState.Failed(host, NearbyRequesterState.Failure.IDENTITY), requester.state.value)
        assertTrue(channel.sent.isEmpty())
        assertTrue(!saved)
    }

    @Test
    fun cancellationOfHungReceivePreventsStalePersistence() = runTest {
        val channel = HungChannel(host)
        val saved = mutableListOf<PairedHost>()
        val requester = requester(channel, PairedHostStore { saved += it })
        val running = async { requester.request(host, JoinAccess.CHAT) }
        channel.sentSignal.await()
        channel.deliver(ack("000102030405060708090a0b0c0d0e0f"))
        channel.receiveSignal.await()

        requester.cancel()
        channel.deliver(welcome(request.nonce.text, hostNonce.text))
        channel.deliver(JoinFrame.encode(JoinFrame.Admitted()))
        running.await()

        assertEquals(NearbyRequesterState.Cancelled(host), requester.state.value)
        assertTrue(saved.isEmpty())
    }

    private fun requester(channel: JoinChannel, store: PairedHostStore): NearbyRequester = NearbyRequester(
        dialer = NearbyRequesterDialer { channel },
        saveHost = { store.saveAndActivate(PairedHost(it.hex, it.hex)) },
        self = { request.browser },
        displayName = request.displayName,
        randomBytes = { size -> ByteArray(size) { it.toByte() } },
        nowSec = { request.createdAtSec },
    )

    private fun ack(id: String): String = checkNotNull(NearbyJoinWire.encodeAcknowledgement(NearbyJoinWire.Acknowledgement(id)))
    private fun welcome(nonce: String, hostNonce: String): String = JoinFrame.encode(JoinFrame.Welcome(nonce, hostNonce))
    private val hostNonce: HostNonce = checkNotNull(HostNonce.of(ByteArray(16) { 3 }))

    private open class FakeChannel(override val remote: JoinNodeId) : JoinChannel {
        val inbound = ArrayDeque<String>()
        val sent = mutableListOf<String>()
        var closed = false
        override suspend fun send(frame: String) { sent += frame }
        override suspend fun receive(): String? = inbound.removeFirstOrNull()
        override suspend fun close() { closed = true }
    }

    private class HungChannel(remote: JoinNodeId) : FakeChannel(remote) {
        private val frames = ArrayDeque<String>()
        private var waiter = CompletableDeferred<String?>()
        val sentSignal = CompletableDeferred<Unit>()
        val receiveSignal = CompletableDeferred<Unit>()

        override suspend fun send(frame: String) {
            super.send(frame)
            sentSignal.complete(Unit)
        }

        override suspend fun receive(): String? {
            receiveSignal.complete(Unit)
            frames.removeFirstOrNull()?.let { return it }
            return waiter.await().also { waiter = CompletableDeferred() }
        }

        fun deliver(frame: String) {
            if (!waiter.complete(frame)) frames += frame
        }

        override suspend fun close() {
            super.close()
            waiter.complete(null)
        }
    }
}
