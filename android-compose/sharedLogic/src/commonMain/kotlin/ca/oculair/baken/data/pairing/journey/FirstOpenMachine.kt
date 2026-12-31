package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.PairingError
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.nearby.join.AdmittedGrant
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequesterState

/**
 * Where a device that has never been set up stands in its first open (the first pairing journey): the
 * Welcome choice, joining a Baken you already use through a device you have,
 * or making this device the first one.
 */
sealed interface FirstOpenStep {
    /** Choose a model source and create the first agent. */
    data object BuildAgent : FirstOpenStep
    /** "I already use Baken" or "Set up Baken here". */
    data object Welcome : FirstOpenStep

    /** This device asked the devices nearby to let it in and waits for one to answer. */
    data object Listening : FirstOpenStep

    /** A device of yours answered: both screens show [code]; approval happens on the other device. */
    data class CheckCode(val code: ComparisonCode) : FirstOpenStep

    /**
     * The other device approved; this one is in, with [grant] as the host reported it (null when it did not say: an
     * older host, or a link, whose grant the inviter set). [ignoredLinks] other pairing links that were still waiting
     * were dropped, because this device is now set up.
     */
    data class YoureIn(val grant: AdmittedGrant? = null, val ignoredLinks: Int = 0) : FirstOpenStep

    /** The fallback: scan the code your other device shows under Devices, Add a device. */
    data object ScanCode : FirstOpenStep

    /** The fallback without a camera: paste the link your other device shares. */
    data object PasteLink : FirstOpenStep

    /** This device becomes the first one of a new Baken. */
    data object SetUpHere : FirstOpenStep

    /** Setting up here needs a model on the device: choose one (and download it) to finish. */
    data object ChooseModel : FirstOpenStep

    /** "I run my own server": the server address, the only place it is asked for. */
    data object Advanced : FirstOpenStep

    /**
     * Something stopped the join; [failure] says what, in plain words, with one way forward: back to [retry] when the
     * step that failed is the one to try again (setting up here, connecting), else [FirstOpenMachine.forward].
     */
    data class Failed(val failure: FirstOpenFailure, val retry: FirstOpenStep? = null) : FirstOpenStep

    /** The journey is over: the app opens on this device's agents. */
    data object Done : FirstOpenStep
}

/** Every way a first open can stop, each with one way forward ([FirstOpenMachine.forward]). */
enum class FirstOpenFailure {
    /** The person saw different codes on the two screens. */
    CODES_DIFFER,

    /** No device of yours answered. */
    NOTHING_NEARBY,

    /** The request or the code ran out of time. */
    CODE_EXPIRED,

    /** The camera may not be used, so a code cannot be scanned. */
    CAMERA_OFF,

    /** Your Baken could not be reached from this device. */
    CANT_REACH,

    /** The other device said the request was not from you ("Not me"). */
    NOT_ME,
}

/** What happens in a first open: the person's choices and what the join reports. */
sealed interface FirstOpenEvent {
    /** Continue to agent setup after choosing this device. */
    data object BuildAgent : FirstOpenEvent
    data object AlreadyUseBaken : FirstOpenEvent
    data object SetUpHere : FirstOpenEvent

    /** Continue on "Set up Baken here" where a model is needed first. */
    data object ChooseModel : FirstOpenEvent
    data object OwnServer : FirstOpenEvent
    data object ScanInstead : FirstOpenEvent
    data object PasteInstead : FirstOpenEvent
    data object Back : FirstOpenEvent

    /** The person saw a different code on this screen than on the other device. */
    data object CodesDiffer : FirstOpenEvent

    /** The joining person verified this exact code on a trusted device. */
    data class CodesMatch(val code: ComparisonCode) : FirstOpenEvent

    /** A search for your devices ended with none answering. */
    data object NothingNearby : FirstOpenEvent

    /** The camera was refused. */
    data object CameraOff : FirstOpenEvent

    /** The nearby join moved on. */
    data class Nearby(val state: NearbyRequesterState) : FirstOpenEvent

    /** A scanned or pasted link moved on; [ignoredLinks] other links were dropped when it paired. */
    data class Link(val state: PairingState, val ignoredLinks: Int = 0) : FirstOpenEvent

    /** A pairing link arrived after this device was set up; [total] have been ignored so far. */
    data class LinkIgnored(val total: Int) : FirstOpenEvent

    /** The failure's one way forward was taken. */
    data object Forward : FirstOpenEvent

    /** This device was set up as the first one, or connected to its own server. */
    data object SetUpFinished : FirstOpenEvent

    /** Setting up here, or connecting to the server, did not work. */
    data object SetUpFailed : FirstOpenEvent

    data object OpenAgents : FirstOpenEvent
}

/**
 * The first-open journey as a pure reducer: every screen of the approved prototype and every failure. A device that
 * cannot look for your other devices ([canListen] false: no nearby discovery on this platform yet) goes to scanning a
 * code wherever another would listen, and one without a camera ([canScan] false) to pasting the link.
 */
internal class FirstOpenMachine(private val canListen: Boolean = true, private val canScan: Boolean = true) {
    fun next(step: FirstOpenStep, event: FirstOpenEvent): FirstOpenStep = when (event) {
        is FirstOpenEvent.Nearby -> if (step.joining()) nearby(step, event.state) else step
        is FirstOpenEvent.Link -> link(step, event.state, event.ignoredLinks)
        is FirstOpenEvent.LinkIgnored -> if (step is FirstOpenStep.YoureIn) step.copy(ignoredLinks = event.total) else step
        FirstOpenEvent.Forward -> (step as? FirstOpenStep.Failed)?.let { it.retry ?: forward(it.failure) } ?: step
        else -> choice(step, event)
    }

    /** Each failure's one way forward (camera off: back to scanning once settings allow the camera). */
    fun forward(failure: FirstOpenFailure): FirstOpenStep = when (failure) {
        FirstOpenFailure.NOTHING_NEARBY, FirstOpenFailure.CODE_EXPIRED, FirstOpenFailure.CANT_REACH -> join()
        FirstOpenFailure.CAMERA_OFF -> FirstOpenStep.ScanCode
        FirstOpenFailure.CODES_DIFFER, FirstOpenFailure.NOT_ME -> FirstOpenStep.Welcome
    }

    private fun choice(step: FirstOpenStep, event: FirstOpenEvent): FirstOpenStep = when (event) {
        FirstOpenEvent.BuildAgent -> if (step == FirstOpenStep.SetUpHere) FirstOpenStep.BuildAgent else step
        FirstOpenEvent.AlreadyUseBaken -> join()
        FirstOpenEvent.SetUpHere -> FirstOpenStep.SetUpHere
        FirstOpenEvent.ChooseModel -> if (step == FirstOpenStep.SetUpHere) FirstOpenStep.ChooseModel else step
        FirstOpenEvent.OwnServer -> FirstOpenStep.Advanced
        FirstOpenEvent.ScanInstead -> FirstOpenStep.ScanCode
        FirstOpenEvent.PasteInstead -> FirstOpenStep.PasteLink
        FirstOpenEvent.Back -> back(step)
        else -> outcome(step, event)
    }

    /** What happened on the current screen; an outcome that belongs to another screen changes nothing. */
    private fun outcome(step: FirstOpenStep, event: FirstOpenEvent): FirstOpenStep {
        val next = when (event) {
            FirstOpenEvent.CodesDiffer -> failed(FirstOpenFailure.CODES_DIFFER).takeIf { step is FirstOpenStep.CheckCode }
            FirstOpenEvent.NothingNearby -> failed(FirstOpenFailure.NOTHING_NEARBY).takeIf { step == FirstOpenStep.Listening }
            FirstOpenEvent.CameraOff -> failed(FirstOpenFailure.CAMERA_OFF).takeIf { step == FirstOpenStep.ScanCode }
            FirstOpenEvent.SetUpFinished -> FirstOpenStep.Done.takeIf { step.settingUp() }
            FirstOpenEvent.SetUpFailed -> FirstOpenStep.Failed(FirstOpenFailure.CANT_REACH, retry = step).takeIf { step.settingUp() }
            FirstOpenEvent.OpenAgents -> FirstOpenStep.Done.takeIf { step is FirstOpenStep.YoureIn }
            else -> null
        }
        return next ?: step
    }

    private fun back(step: FirstOpenStep): FirstOpenStep = when (step) {
        FirstOpenStep.BuildAgent, FirstOpenStep.Advanced, FirstOpenStep.ChooseModel -> FirstOpenStep.SetUpHere
        FirstOpenStep.ScanCode, FirstOpenStep.PasteLink -> join().takeIf { it != step } ?: FirstOpenStep.Welcome
        is FirstOpenStep.YoureIn, FirstOpenStep.Done -> step
        else -> FirstOpenStep.Welcome
    }

    private fun nearby(step: FirstOpenStep, state: NearbyRequesterState): FirstOpenStep = when (state) {
        is NearbyRequesterState.Comparing -> FirstOpenStep.CheckCode(state.code)
        is NearbyRequesterState.Admitted -> FirstOpenStep.YoureIn(state.grant)
        is NearbyRequesterState.Refused -> failed(FirstOpenFailure.NOT_ME)
        is NearbyRequesterState.Failed -> failed(nearbyFailure(state.reason))
        else -> step
    }

    private fun nearbyFailure(reason: NearbyRequesterState.Failure): FirstOpenFailure = when (reason) {
        NearbyRequesterState.Failure.EXPIRED -> FirstOpenFailure.CODE_EXPIRED
        else -> FirstOpenFailure.CANT_REACH
    }

    /**
     * A link's outcome. A pairing that committed is in wherever the person has gone since (leaving a fallback withdraws
     * only one that has not); its failures and the trust prompt belong to the scan and paste screens.
     */
    private fun link(step: FirstOpenStep, state: PairingState, ignoredLinks: Int = 0): FirstOpenStep = when {
        state is PairingState.Paired -> if (step == FirstOpenStep.Done) step else FirstOpenStep.YoureIn(ignoredLinks = ignoredLinks)
        state is PairingState.Failed && step.linking() -> linkFailure(state.error)?.let(::failed) ?: step
        else -> step
    }

    /** The link errors that end the attempt; the rest (a wrong or damaged code) stay on the scan screen to retry. */
    private fun linkFailure(error: PairingError): FirstOpenFailure? = when (error) {
        PairingError.EXPIRED, PairingError.INVITE_INVALID -> FirstOpenFailure.CODE_EXPIRED
        PairingError.HOST_UNREACHABLE -> FirstOpenFailure.CANT_REACH
        else -> null
    }

    /** Where joining starts on this device: listening for your devices, else scanning, else pasting. */
    private fun join(): FirstOpenStep = when {
        canListen -> FirstOpenStep.Listening
        canScan -> FirstOpenStep.ScanCode
        else -> FirstOpenStep.PasteLink
    }

    private fun failed(failure: FirstOpenFailure) = FirstOpenStep.Failed(failure)

    private fun FirstOpenStep.joining() = this == FirstOpenStep.Listening || this is FirstOpenStep.CheckCode

    private fun FirstOpenStep.settingUp() =
        this == FirstOpenStep.BuildAgent || this == FirstOpenStep.SetUpHere ||
            this == FirstOpenStep.Advanced || this == FirstOpenStep.ChooseModel

    private fun FirstOpenStep.linking() = this == FirstOpenStep.ScanCode || this == FirstOpenStep.PasteLink
}
