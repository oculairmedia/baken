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
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryEvent
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoverySubscription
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

    internal class Ports(private val pending: String? = null) : FirstOpenPorts {
        val saveGate = CompletableDeferred<Unit>()
        val redeemGate = CompletableDeferred<Unit>()
        val saved = mutableListOf<PairedHost>()
        var setUpFails = false
        var pendingTaken = false
        var setUpCancelled = false

        /** The device's clock; moved forward to expire links. */
        var now = 1_000L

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
            override fun nowMs(): Long = now
        }

        override suspend fun setUpHere(model: SetUpModel?) {
            try {
                saveGate.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                setUpCancelled = true
                throw cancelled
            }
            if (setUpFails) error("no runtime")
            usedModel = model
        }

        override suspend fun connect(address: String) = setUpHere(null)

        var nextLink: String? = pending
        var linkArrivalFlow: kotlinx.coroutines.flow.Flow<Int> = kotlinx.coroutines.flow.emptyFlow()
        var usedModel: SetUpModel? = null
        override var models: SetUpModels? = null

        override val linkArrivals: kotlinx.coroutines.flow.Flow<Int> get() = linkArrivalFlow

        override fun takePendingLink(): String? = nextLink.also { pendingTaken = true; nextLink = null }
    }

    @Test
    fun stalledDiscoveryStopsAtTenSecondsAndOffersScanOrPaste() = runTest {
        val stalled = object : NearbyHostDiscoveryPort, NearbyHostDiscoverySubscription {
            var closed = false
            override suspend fun startSearch(durationMs: Int) = this
            override suspend fun next(): NearbyHostDiscoveryEvent = kotlinx.coroutines.awaitCancellation()
            override suspend fun close() { closed = true }
        }
        val base = Ports()
        val ports = object : FirstOpenPorts by base {
            override val pairing = object : PairingPorts by base.pairing {
                override val nearbyHostDiscovery = stalled
            }
        }
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.AlreadyUseBaken)
        val listening = backgroundScope.launch { journey.listen() }
        testScheduler.advanceTimeBy(9_999)
        assertEquals(FirstOpenStep.Listening, journey.step.value)
        testScheduler.advanceTimeBy(2)
        assertEquals(FirstOpenStep.Failed(FirstOpenFailure.NOTHING_NEARBY), journey.step.value)
        assertTrue(stalled.closed && listening.isCompleted)
        journey.send(FirstOpenEvent.ScanInstead)
        assertEquals(FirstOpenStep.ScanCode, journey.step.value)
        journey.send(FirstOpenEvent.PasteInstead)
        assertEquals(FirstOpenStep.PasteLink, journey.step.value)
    }

    private class FakeModels : SetUpModels {
        val notYet = SetUpModel("m1", "Gemma", 2_000_000_000L, SetUpModel.State.NotDownloaded)
        val ready = SetUpModel("m2", "Qwen", 1_500_000_000L, SetUpModel.State.Ready)
        override val models = kotlinx.coroutines.flow.MutableStateFlow(listOf(notYet, ready))
        override fun download(model: SetUpModel) = Unit
        override fun cancel(model: SetUpModel) = Unit
    }

    private fun link(nodeId: String = this.nodeId, expires: Long = 100_000L): String {
        val secret = "invite:" + "5".repeat(64)
        val json = """{"version":1,"node_id":"$nodeId","signed_secret":"$secret","expires_at_ms":$expires,"signature":"s"}"""
        val envelope = "letta-qr-v1." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
        return PairLink(envelope, "h:1").encode()
    }

    @Test
    fun aFailureReachesOnlyTheScreenThatStartedIt() = runTest {
        val ports = Ports().apply { setUpFails = true }
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.send(FirstOpenEvent.OwnServer)
        val connecting = launch { journey.connect("ws://box:4500") }
        testScheduler.runCurrent()
        // The failure lands after the person left Advanced: it changes nothing on Set up here.
        journey.send(FirstOpenEvent.Back)
        ports.saveGate.complete(Unit)
        connecting.join()
        assertEquals(FirstOpenStep.SetUpHere, journey.step.value)
    }

    @Test
    fun aSetupThatAlreadyStoredItsConfigIsDoneEvenAfterBack() = runTest {
        val ports = Ports()
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.send(FirstOpenEvent.OwnServer)
        val connecting = launch { journey.connect("ws://box:4500") }
        testScheduler.runCurrent()
        journey.send(FirstOpenEvent.Back)
        ports.saveGate.complete(Unit)
        connecting.join()
        assertEquals(FirstOpenStep.Done, journey.step.value, "a stored backend is not left behind Welcome")
    }

    @Test
    fun aSaveAlreadyRunningWhenBackComesFinishesAndIsNotCancelled() = runTest {
        val ports = Ports()
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.send(FirstOpenEvent.OwnServer)
        val connecting = launch { journey.connect("ws://box:4500") }
        testScheduler.runCurrent()
        journey.send(FirstOpenEvent.Back)
        connecting.cancel()
        ports.saveGate.complete(Unit)
        connecting.join()
        assertTrue(!ports.setUpCancelled, "a started save is never cut off half stored")
        assertEquals(FirstOpenStep.Done, journey.step.value)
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
    fun settingUpOnADeviceThatNeedsAModelFinishesOnlyWithADownloadedOne() = runTest {
        val models = FakeModels()
        val ports = Ports().apply { this.models = models; saveGate.complete(Unit) }
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.setUpHere()
        assertEquals(FirstOpenStep.ChooseModel, journey.step.value, "Continue asks for a model first")

        journey.setUpWith(models.notYet)
        assertEquals(FirstOpenStep.ChooseModel, journey.step.value, "a model not downloaded never completes setup")
        assertEquals(null, ports.usedModel)

        journey.setUpWith(models.ready)
        assertEquals(FirstOpenStep.Done, journey.step.value)
        assertEquals(models.ready, ports.usedModel)
    }

    @Test
    fun aLinkOpenedAgainWhileTheJourneyShowsIsTakenOnce() = runTest {
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = null).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        testScheduler.runCurrent()
        assertEquals(FirstOpenStep.Welcome, journey.step.value)

        ports.nextLink = link()
        arrivals.value += 1
        testScheduler.runCurrent()
        taking.cancel()

        assertEquals(FirstOpenStep.PasteLink, journey.step.value)
        assertIs<PairingState.ConfirmHost>(journey.link.state.value)
        assertEquals(null, ports.nextLink, "taken once")
    }

    @Test
    fun aSecondLinkWaitsWhileATrustPromptIsOpenAndIsShownOnceThatOneIsSettled() = runTest {
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = link()).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        val following = backgroundScope.launch { journey.followLink() }
        testScheduler.runCurrent()
        val first = assertIs<PairingState.ConfirmHost>(journey.link.state.value)

        ports.nextLink = link(nodeId = "cd".repeat(30) + "abef")
        arrivals.value += 1
        testScheduler.runCurrent()
        assertEquals(first, journey.link.state.value, "the open prompt is not replaced under the person")
        assertEquals(null, ports.nextLink, "the second link was taken, not lost")

        journey.link.cancel()
        testScheduler.runCurrent()
        taking.cancel()
        following.cancel()
        val second = assertIs<PairingState.ConfirmHost>(journey.link.state.value)
        assertEquals("cd".repeat(30) + "abef", second.nodeId)
    }

    @Test
    fun queuedLinksThatFailTheSameWayStillReachTheNextGoodOne() = runTest {
        // Prompt A is open; B and C queue. A expires, B is expired too (the same Failed state), C is fresh.
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = link()).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        val following = backgroundScope.launch { journey.followLink() }
        testScheduler.runCurrent()
        assertIs<PairingState.ConfirmHost>(journey.link.state.value)
        val later = 10_000_000L
        for (queued in listOf(link(nodeId = "cd".repeat(30) + "abef"), link(nodeId = "ef".repeat(30) + "abcd", expires = later * 2))) {
            ports.nextLink = queued
            arrivals.value += 1
            testScheduler.runCurrent()
        }

        // Time passes: A and B (both expiring at 100 s) are now expired; C (expiring at 20 000 s) is still fresh.
        // A is confirmed and fails as expired; B then fails with that very same state, which a state flow does
        // not emit again.
        ports.now = later
        assertIs<PairingState.Failed>(journey.link.confirm())
        testScheduler.runCurrent()
        taking.cancel()
        following.cancel()

        val shown = assertIs<PairingState.ConfirmHost>(journey.link.state.value, "the queue moved past B to C")
        assertEquals("ef".repeat(30) + "abcd", shown.nodeId)
        assertEquals(FirstOpenStep.PasteLink, journey.step.value, "C's prompt shows; A's expiry did not end the journey")
    }

    @Test
    fun linksStillQueuedWhenAPairingSucceedsAreDroppedAndSaidSo() = runTest {
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = link()).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        val following = backgroundScope.launch { journey.followLink() }
        testScheduler.runCurrent()
        ports.nextLink = link(nodeId = "cd".repeat(30) + "abef")
        arrivals.value += 1
        testScheduler.runCurrent()

        ports.redeemGate.complete(Unit)
        val outcome = journey.link.confirm()
        testScheduler.runCurrent()
        taking.cancel()
        following.cancel()

        assertIs<PairingState.Paired>(outcome)
        assertEquals(FirstOpenStep.YoureIn(ignoredLinks = 1), journey.step.value)
        assertEquals(listOf(nodeId), ports.saved.map { it.nodeId }, "only the first link paired; the waiting one was not used")
    }

    @Test
    fun aLinkArrivingAfterThePairingSucceededNeverReplacesYoureIn() = runTest {
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = link()).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        val following = backgroundScope.launch { journey.followLink() }
        testScheduler.runCurrent()
        ports.redeemGate.complete(Unit)
        assertIs<PairingState.Paired>(journey.link.confirm())
        testScheduler.runCurrent()
        assertEquals(FirstOpenStep.YoureIn(), journey.step.value)
        // Leaving the paste screen for "You're in" cleared the flow back to Idle; the device is still set up.
        assertEquals(PairingState.Idle, journey.link.state.value)

        ports.nextLink = link(nodeId = "cd".repeat(30) + "abef")
        arrivals.value += 1
        testScheduler.runCurrent()
        taking.cancel()
        following.cancel()

        assertEquals(FirstOpenStep.YoureIn(ignoredLinks = 1), journey.step.value)
        assertEquals(PairingState.Idle, journey.link.state.value, "no new prompt was opened")
    }

    @Test
    fun whenTheLastQueuedLinkFailsLikeThePreviousOneThatFailureReachesTheScreen() = runTest {
        // Prompt A and the only queued link B both expire: the queue drains on B's failure, which equals A's.
        val arrivals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val ports = Ports(pending = link()).apply { linkArrivalFlow = arrivals }
        val journey = FirstOpenJourney(ports)
        val taking = backgroundScope.launch { journey.linkArrivals.collect { journey.takePendingLink() } }
        val following = backgroundScope.launch { journey.followLink() }
        testScheduler.runCurrent()
        ports.nextLink = link(nodeId = "cd".repeat(30) + "abef")
        arrivals.value += 1
        testScheduler.runCurrent()

        ports.now = 10_000_000L
        assertIs<PairingState.Failed>(journey.link.confirm())
        testScheduler.runCurrent()
        taking.cancel()
        following.cancel()

        assertEquals(FirstOpenStep.Failed(FirstOpenFailure.CODE_EXPIRED), journey.step.value)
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
