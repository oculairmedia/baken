package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.PairLink
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.QrModules
import ca.oculair.baken.data.pairing.RedeemOutcome
import ca.oculair.baken.data.pairing.composition.PairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The first-open journey over its ports: a setup result reaches only the screen that started it, a link that opened
 * the app stops at the trust prompt, and leaving the fallbacks withdraws a link pairing that has not committed.
 */
@OptIn(ExperimentalEncodingApi::class)
class FirstOpenJourneyTest {
    private val nodeId = "ab".repeat(30) + "cdef"

    private class Ports(private val pending: String? = null) : FirstOpenPorts {
        val saveGate = CompletableDeferred<Unit>()
        val redeemGate = CompletableDeferred<Unit>()
        val saved = mutableListOf<PairedHost>()
        var setUpFails = false
        var pendingTaken = false
        var setUpCancelled = false

        override val firstOpen = true
        override val canSetUpHere = true
        override val pairing: PairingPorts = object : PairingPorts {
            override suspend fun loadIdentityKey(): ByteArray = ByteArray(32) { 7 }
            override val network: PairingNetwork = object : PairingNetwork {
                override fun redeemer(identityKey: suspend () -> ByteArray) = PairingRedeemer { invite, _ ->
                    identityKey()
                    redeemGate.await()
                    RedeemOutcome.Paired(PairedHost(invite.nodeId, "${invite.nodeId}@h:1"), alreadyPaired = false)
                }

                override fun nodeIdOf(secretKey: ByteArray): String = "self"
            }
            override val hostStore = PairedHostStore { saved += it }
            override val confirmedHosts = ConfirmedHostSession()
            override val deviceName = "Pixel 9 Pro"
            override val adminRpc = null
            override val qrEncoder = QrEncoder { QrModules(1) { _, _ -> true } }
            override fun nowMs(): Long = 1_000L
        }

        override suspend fun setUpHere() {
            try {
                saveGate.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                setUpCancelled = true
                throw cancelled
            }
            if (setUpFails) error("no runtime")
        }

        override suspend fun connect(address: String) = setUpHere()

        override fun takePendingLink(): String? = pending.also { pendingTaken = true }
    }

    private fun link(): String {
        val secret = "invite:" + "5".repeat(64)
        val json = """{"version":1,"node_id":"$nodeId","signed_secret":"$secret","expires_at_ms":100000,"signature":"s"}"""
        val envelope = "letta-qr-v1." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
        return PairLink(envelope, "h:1").encode()
    }

    @Test
    fun aSetupResultReachesOnlyTheScreenThatStartedIt() = runTest {
        for (fails in listOf(false, true)) {
            val ports = Ports().apply { setUpFails = fails }
            val journey = FirstOpenJourney(ports)
            journey.send(FirstOpenEvent.SetUpHere)
            journey.send(FirstOpenEvent.OwnServer)
            val connecting = launch { journey.connect("ws://box:4500") }
            testScheduler.runCurrent()
            journey.send(FirstOpenEvent.Back)
            ports.saveGate.complete(Unit)
            connecting.join()
            assertEquals(FirstOpenStep.SetUpHere, journey.step.value, "a stale ${if (fails) "failure" else "success"}")
        }
    }

    @Test
    fun backCancelsASetupStillRunning() = runTest {
        val ports = Ports()
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.send(FirstOpenEvent.OwnServer)
        val connecting = launch { journey.connect("ws://box:4500") }
        testScheduler.runCurrent()
        journey.send(FirstOpenEvent.Back)
        testScheduler.runCurrent()
        connecting.join()
        assertTrue(ports.setUpCancelled, "Back cancels the operation it leaves")
        assertEquals(FirstOpenStep.SetUpHere, journey.step.value)
    }

    @Test
    fun aSetupResultOnItsOwnScreenFinishesOrOffersRetry() = runTest {
        val ok = Ports().apply { saveGate.complete(Unit) }
        FirstOpenJourney(ok).apply { send(FirstOpenEvent.SetUpHere); setUpHere() }.also {
            assertEquals(FirstOpenStep.Done, it.step.value)
        }
        val failing = Ports().apply { setUpFails = true; saveGate.complete(Unit) }
        FirstOpenJourney(failing).apply { send(FirstOpenEvent.SetUpHere); send(FirstOpenEvent.OwnServer); connect("box") }.also {
            assertEquals(FirstOpenStep.Failed(FirstOpenFailure.CANT_REACH, retry = FirstOpenStep.Advanced), it.step.value)
        }
    }

    @Test
    fun aLinkThatOpenedTheAppStopsAtTheTrustPromptAndWithoutOneItIsWelcome() {
        val linked = FirstOpenJourney(Ports(pending = link())).apply { takePendingLink() }
        assertEquals(FirstOpenStep.PasteLink, linked.step.value)
        assertIs<PairingState.ConfirmHost>(linked.link.state.value)

        val plain = Ports()
        val welcome = FirstOpenJourney(plain).apply { takePendingLink() }
        assertTrue(plain.pendingTaken)
        assertEquals(FirstOpenStep.Welcome, welcome.step.value)
        assertEquals(PairingState.Idle, welcome.link.state.value)
    }

    @Test
    fun leavingTheFallbacksWithdrawsALinkPairingThatHasNotCommitted() = runTest {
        val ports = Ports()
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.AlreadyUseBaken)
        assertEquals(FirstOpenStep.ScanCode, journey.step.value)
        journey.link.submit(link())
        val confirming = launch { journey.link.confirm() }
        testScheduler.runCurrent()
        assertIs<PairingState.Pairing>(journey.link.state.value)

        journey.send(FirstOpenEvent.Back)
        ports.redeemGate.complete(Unit)
        confirming.join()

        assertEquals(FirstOpenStep.Welcome, journey.step.value)
        assertEquals(PairingState.Idle, journey.link.state.value)
        assertEquals(emptyList(), ports.saved, "nothing was saved behind Welcome")
    }
}
