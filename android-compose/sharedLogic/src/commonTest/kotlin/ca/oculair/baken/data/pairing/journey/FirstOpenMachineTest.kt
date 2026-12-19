package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairingError
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.nearby.join.AdmittedGrant
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequesterState
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequesterState.Failure
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pairing journey 1 (letta-mobile-fdkd9) as the approved prototype draws it: every transition from Welcome to "You're
 * in", both fallbacks, setting up here and Advanced, and every failure with its one way forward.
 */
class FirstOpenMachineTest {
    private val machine = FirstOpenMachine()
    private val host = JoinFixtures.host
    private val code = ComparisonCode.of(host, JoinFixtures.request, checkNotNull(HostNonce.of(ByteArray(16) { it.toByte() })))

    private fun FirstOpenStep.then(vararg events: FirstOpenEvent): FirstOpenStep =
        events.fold(this) { step, event -> machine.next(step, event) }

    private fun nearby(state: NearbyRequesterState) = FirstOpenEvent.Nearby(state)

    private fun failed(failure: FirstOpenFailure) = FirstOpenStep.Failed(failure)

    @Test
    fun alreadyUsingBakenListensThenComparesThenIsIn() {
        val listening = FirstOpenStep.Welcome.then(FirstOpenEvent.AlreadyUseBaken)
        assertEquals(FirstOpenStep.Listening, listening)
        assertEquals(FirstOpenStep.Listening, listening.then(nearby(NearbyRequesterState.Requesting(host))))
        assertEquals(FirstOpenStep.Listening, listening.then(nearby(NearbyRequesterState.WaitingForApproval(host))))
        val comparing = listening.then(nearby(NearbyRequesterState.Comparing(host, code)))
        assertEquals(FirstOpenStep.CheckCode(code), comparing)
        val grant = AdmittedGrant(JoinAccess.CHAT, setOf("a1"))
        val inside = comparing.then(nearby(NearbyRequesterState.Admitted(host, grant)))
        assertEquals(FirstOpenStep.YoureIn(grant), inside)
        assertEquals(FirstOpenStep.Done, inside.then(FirstOpenEvent.OpenAgents))
    }

    @Test
    fun theFallbacksScanOrPasteALinkAndALinkThatPairsIsIn() {
        val listening = FirstOpenStep.Welcome.then(FirstOpenEvent.AlreadyUseBaken)
        assertEquals(FirstOpenStep.ScanCode, listening.then(FirstOpenEvent.ScanInstead))
        assertEquals(FirstOpenStep.PasteLink, listening.then(FirstOpenEvent.PasteInstead))
        assertEquals(FirstOpenStep.PasteLink, listening.then(FirstOpenEvent.ScanInstead, FirstOpenEvent.PasteInstead))
        val paired = PairingState.Paired(PairedHost(host.hex, "${host.hex}@10.0.0.2:4500"), alreadyPaired = false)
        for (fallback in listOf(FirstOpenStep.ScanCode, FirstOpenStep.PasteLink)) {
            assertEquals(fallback, fallback.then(FirstOpenEvent.Link(PairingState.ConfirmHost(host.hex, 0L))))
            assertEquals(fallback, fallback.then(FirstOpenEvent.Link(PairingState.Pairing("fp"))))
            assertEquals(FirstOpenStep.YoureIn(), fallback.then(FirstOpenEvent.Link(paired)))
            assertEquals(FirstOpenStep.Listening, fallback.then(FirstOpenEvent.Back))
        }
    }

    @Test
    fun settingUpHereMakesThisTheFirstDeviceAndAdvancedAsksForTheServer() {
        val setUp = FirstOpenStep.Welcome.then(FirstOpenEvent.SetUpHere)
        assertEquals(FirstOpenStep.SetUpHere, setUp)
        assertEquals(FirstOpenStep.Done, setUp.then(FirstOpenEvent.SetUpFinished))
        val advanced = setUp.then(FirstOpenEvent.OwnServer)
        assertEquals(FirstOpenStep.Advanced, advanced)
        assertEquals(FirstOpenStep.Done, advanced.then(FirstOpenEvent.SetUpFinished))
        assertEquals(FirstOpenStep.SetUpHere, advanced.then(FirstOpenEvent.Back))
        assertEquals(FirstOpenStep.Welcome, setUp.then(FirstOpenEvent.Back))
    }

    @Test
    fun codesDifferStopsTheJoinAndStartsAgainAtWelcome() {
        val stopped = FirstOpenStep.CheckCode(code).then(FirstOpenEvent.CodesDiffer)
        assertEquals(failed(FirstOpenFailure.CODES_DIFFER), stopped)
        assertEquals(FirstOpenStep.Welcome, stopped.then(FirstOpenEvent.Forward))
    }

    @Test
    fun noDeviceNearbyTriesAgainOrScans() {
        val none = FirstOpenStep.Listening.then(FirstOpenEvent.NothingNearby)
        assertEquals(failed(FirstOpenFailure.NOTHING_NEARBY), none)
        assertEquals(FirstOpenStep.Listening, none.then(FirstOpenEvent.Forward))
        assertEquals(FirstOpenStep.ScanCode, none.then(FirstOpenEvent.ScanInstead))
    }

    @Test
    fun anExpiredRequestOrLinkShowsANewCode() {
        val timedOut = nearby(NearbyRequesterState.Failed(host, Failure.EXPIRED))
        assertEquals(failed(FirstOpenFailure.CODE_EXPIRED), FirstOpenStep.CheckCode(code).then(timedOut))
        for (error in listOf(PairingError.EXPIRED, PairingError.INVITE_INVALID)) {
            val expired = FirstOpenStep.ScanCode.then(FirstOpenEvent.Link(PairingState.Failed(error)))
            assertEquals(failed(FirstOpenFailure.CODE_EXPIRED), expired)
            assertEquals(FirstOpenStep.Listening, expired.then(FirstOpenEvent.Forward))
        }
    }

    @Test
    fun theCameraOffOpensSettingsOrPastesALink() {
        val off = FirstOpenStep.ScanCode.then(FirstOpenEvent.CameraOff)
        assertEquals(failed(FirstOpenFailure.CAMERA_OFF), off)
        assertEquals(FirstOpenStep.ScanCode, off.then(FirstOpenEvent.Forward))
        assertEquals(FirstOpenStep.PasteLink, off.then(FirstOpenEvent.PasteInstead))
    }

    @Test
    fun anUnreachableBakenTriesAgain() {
        for (reason in listOf(Failure.DIAL, Failure.IDENTITY, Failure.ACK, Failure.PROTOCOL, Failure.SAVE)) {
            val down = FirstOpenStep.Listening.then(nearby(NearbyRequesterState.Failed(host, reason)))
            assertEquals(failed(FirstOpenFailure.CANT_REACH), down, "$reason")
            assertEquals(FirstOpenStep.Listening, down.then(FirstOpenEvent.Forward))
        }
        assertEquals(
            failed(FirstOpenFailure.CANT_REACH),
            FirstOpenStep.PasteLink.then(FirstOpenEvent.Link(PairingState.Failed(PairingError.HOST_UNREACHABLE, retryable = true))),
        )
        val setUpFailed = FirstOpenStep.Advanced.then(FirstOpenEvent.SetUpFailed)
        assertEquals(FirstOpenStep.Failed(FirstOpenFailure.CANT_REACH, retry = FirstOpenStep.Advanced), setUpFailed)
        assertEquals(FirstOpenStep.Advanced, setUpFailed.then(FirstOpenEvent.Forward))
    }

    @Test
    fun notMeOnTheOtherDeviceJoinsNothing() {
        val refused = FirstOpenStep.CheckCode(code).then(nearby(NearbyRequesterState.Refused(host)))
        assertEquals(failed(FirstOpenFailure.NOT_ME), refused)
        assertEquals(FirstOpenStep.Welcome, refused.then(FirstOpenEvent.Forward))
    }

    @Test
    fun aWrongOrDamagedLinkStaysOnTheScanScreenToRetry() {
        for (error in listOf(PairingError.NOT_A_PAIRING_CODE, PairingError.MALFORMED, PairingError.HOST_MISMATCH)) {
            assertEquals(FirstOpenStep.ScanCode, FirstOpenStep.ScanCode.then(FirstOpenEvent.Link(PairingState.Failed(error))))
        }
    }

    @Test
    fun outcomesThatBelongToAnotherScreenChangeNothing() {
        val admitted = nearby(NearbyRequesterState.Admitted(host))
        assertEquals(FirstOpenStep.Welcome, FirstOpenStep.Welcome.then(admitted, FirstOpenEvent.CodesDiffer, FirstOpenEvent.NothingNearby))
        assertEquals(FirstOpenStep.SetUpHere, FirstOpenStep.SetUpHere.then(admitted, FirstOpenEvent.CameraOff, FirstOpenEvent.OpenAgents))
        assertEquals(FirstOpenStep.Listening, FirstOpenStep.Listening.then(FirstOpenEvent.Link(PairingState.Failed(PairingError.EXPIRED))))
        assertEquals(FirstOpenStep.YoureIn(), FirstOpenStep.YoureIn().then(FirstOpenEvent.Back, FirstOpenEvent.SetUpFinished))
        assertEquals(FirstOpenStep.Welcome, FirstOpenStep.Welcome.then(FirstOpenEvent.Forward))
    }

    @Test
    fun aDeviceThatCannotLookForDevicesScansAndOneWithoutACameraPastes() {
        val noNearby = FirstOpenMachine(canListen = false)
        assertEquals(FirstOpenStep.ScanCode, noNearby.next(FirstOpenStep.Welcome, FirstOpenEvent.AlreadyUseBaken))
        assertEquals(FirstOpenStep.Welcome, noNearby.next(FirstOpenStep.ScanCode, FirstOpenEvent.Back))
        assertEquals(FirstOpenStep.ScanCode, noNearby.forward(FirstOpenFailure.NOTHING_NEARBY))
        val browser = FirstOpenMachine(canListen = false, canScan = false)
        assertEquals(FirstOpenStep.PasteLink, browser.next(FirstOpenStep.Welcome, FirstOpenEvent.AlreadyUseBaken))
        assertEquals(FirstOpenStep.Welcome, browser.next(FirstOpenStep.PasteLink, FirstOpenEvent.Back))
    }
}
