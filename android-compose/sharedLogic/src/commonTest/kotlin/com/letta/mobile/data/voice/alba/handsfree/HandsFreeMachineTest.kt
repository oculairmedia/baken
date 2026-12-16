package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.handsfree.effect.CaptureOrigin
import com.letta.mobile.data.voice.alba.handsfree.effect.ChimeTone
import com.letta.mobile.data.voice.alba.handsfree.effect.EndCallWhy
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.effect.SelectWhy
import com.letta.mobile.data.voice.alba.handsfree.input.DirectOutcome
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.handsfree.machine.HandsFreeMachine
import com.letta.mobile.data.voice.alba.handsfree.machine.HandsFreeModel
import com.letta.mobile.data.voice.alba.lease.LeaseLossReason
import com.letta.mobile.data.voice.alba.lease.TurnClaim
import com.letta.mobile.data.voice.alba.live.CallEnd
import com.letta.mobile.data.voice.alba.live.CallEndCause
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AutoEndKind
import com.letta.mobile.data.voice.alba.wire.LeaseDenial
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import com.letta.mobile.data.voice.alba.wire.TriageLease
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageSeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The hands-free state machine's main flows, as the prototype's `engine.ts` behaves. */
class HandsFreeMachineTest {
    private val epoch = LeaseEpoch(1)

    /** A run of the machine: the model and every effect asked for so far. */
    private class Run(var model: HandsFreeModel) {
        val effects = mutableListOf<HandsFreeEffect>()

        fun send(vararg inputs: HandsFreeInput): Run = apply {
            inputs.forEach {
                val step = HandsFreeMachine.reduce(model, it)
                model = step.model
                effects += step.effects
            }
        }

        fun clear(): Run = apply { effects.clear() }

        val mode get() = model.mode
        inline fun <reified T : HandsFreeEffect> all(): List<T> = effects.filterIsInstance<T>()
        inline fun <reified T : HandsFreeEffect> has(): Boolean = effects.any { it is T }
    }

    private fun run(settings: AlbaHandsFreeSettings = AlbaHandsFreeSettings.Defaults) = Run(HandsFreeModel.initial(settings, "test"))

    private fun speech(ms: Int = 80, level: Float = 0.1f, albaTalking: Boolean = false, albaAudible: Boolean = false) =
        HandsFreeInput.Mic(level, ms, albaTalking = albaTalking, albaAudible = albaAudible)

    private fun silence(ms: Int = 80, albaTalking: Boolean = false, albaAudible: Boolean = false) =
        HandsFreeInput.Mic(0f, ms, albaTalking = albaTalking, albaAudible = albaAudible)

    private fun Run.frames(count: Int, input: () -> HandsFreeInput): Run = apply { repeat(count) { send(input()) } }

    private fun armed(settings: AlbaHandsFreeSettings = AlbaHandsFreeSettings.Defaults): Run = run(settings).apply {
        send(HandsFreeInput.Arm, HandsFreeInput.AudioReady, HandsFreeInput.SelectDone(epoch), HandsFreeInput.Quiet)
        clear()
    }

    private fun direct(why: String = "lookup", job: String? = "j7") = TriageResponse(
        route = "direct", why = why, transcript = AlbaText("words"), lease = TriageLease(epoch), job = job?.let(::AlbaJobId), ack = "One sec.",
    )

    private fun escalate(seed: String? = "prefill") =
        TriageResponse(route = "escalate", why = "needs_dialogue", transcript = AlbaText("words"), lease = TriageLease(epoch), seed = seed)

    /** Wake, grant the turn and speak a request through to the point the capture ends. */
    private fun Run.captured(): Run = apply {
        send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        frames(5) { speech() }
        frames(10) { silence() }
    }

    // ---- arming

    @Test
    fun turningHandsFreeOnOpensTheAudioSelectsTheDeviceAndListensOnceQuiet() {
        val run = run()
        run.send(HandsFreeInput.Arm)
        assertEquals(HandsFreeMode.ARMING, run.mode)
        assertEquals(HandsFreeEffect.OpenAudio(needWake = true), run.effects.single())
        run.clear().send(HandsFreeInput.AudioReady)
        assertEquals(listOf<HandsFreeEffect>(HandsFreeEffect.Select(SelectWhy.ARM)), run.effects)
        run.clear().send(HandsFreeInput.SelectDone(epoch))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.AwaitQuiet>())
        run.send(HandsFreeInput.Quiet)
        assertEquals(HandsFreeMode.ARMED, run.mode)
        assertEquals(epoch, run.model.view.epoch)
        assertEquals(LeaseFocus.YOU, run.model.view.focus)
    }

    @Test
    fun anUnreachableSidecarWhileArmingFallsBackToTheCascade() {
        val run = run().send(HandsFreeInput.Arm, HandsFreeInput.AudioReady).clear()
        run.send(HandsFreeInput.SelectDone(null, reachable = false))
        assertEquals(HandsFreeMode.OFF, run.mode)
        assertEquals(AlbaFallbackReason.SIDECAR_UNREACHABLE, run.all<HandsFreeEffect.Fallback>().single().reason)
        assertTrue(run.has<HandsFreeEffect.CloseAudio>())
    }

    @Test
    fun aWakeDeviceThatCannotBecomeActiveStaysArmedAsStandby() {
        val run = run().send(HandsFreeInput.Arm, HandsFreeInput.AudioReady, HandsFreeInput.SelectDone(null), HandsFreeInput.Quiet)
        assertEquals(HandsFreeMode.ARMED, run.mode)
        assertNull(run.model.view.epoch)
        assertEquals(HandsFreeNotice.SELECT_FAILED, run.model.view.notice)
    }

    @Test
    fun theMicrophoneOrWakeWordFailingToStartTurnsEverythingOff() {
        val run = run().send(HandsFreeInput.Arm, HandsFreeInput.AudioFailed)
        assertEquals(HandsFreeMode.OFF, run.mode)
        assertEquals(HandsFreeNotice.ARM_FAILED, run.model.view.notice)
        assertEquals(false, run.model.view.handsFree)
    }

    @Test
    fun turningHandsFreeOffReleasesTheLeaseAndTheMicrophone() {
        val run = armed()
        run.send(HandsFreeInput.Disarm)
        assertEquals(HandsFreeMode.OFF, run.mode)
        assertTrue(run.has<HandsFreeEffect.ReleaseLease>())
        assertTrue(run.has<HandsFreeEffect.CloseAudio>())
        assertNull(run.model.view.epoch)
    }

    // ---- wake and capture

    @Test
    fun aWakeStartsTheCaptureAtOnceWithPrerollAndAsksForTheTurnInParallel() {
        val run = armed()
        run.send(HandsFreeInput.WakeDetected)
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
        val start = run.all<HandsFreeEffect.StartCapture>().single()
        assertEquals(350, start.prerollMs)
        assertEquals(CaptureOrigin.WAKE, start.origin)
        assertTrue(run.has<HandsFreeEffect.ClaimTurn>())
        assertTrue(run.all<HandsFreeEffect.Chime>().isEmpty(), "the chime waits for the grant")
    }

    @Test
    fun theChimePlaysOnlyOnceTheTurnIsGranted() {
        val run = armed().send(HandsFreeInput.WakeDetected).clear()
        run.send(HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        assertEquals(ChimeTone.UP, run.all<HandsFreeEffect.Chime>().single().tone)
    }

    @Test
    fun theWakeIsIgnoredWhileAlbaIsPlayingOrJustFinished() {
        val run = armed()
        run.send(HandsFreeInput.Mic(0f, 80, playing = true))
        assertTrue(run.model.wakeSuppressed)
        run.send(HandsFreeInput.WakeDetected)
        assertEquals(HandsFreeMode.ARMED, run.mode, "no wake while playing (R5)")
        run.send(HandsFreeInput.Mic(0f, 80, playing = false, quietForMs = 399))
        assertTrue(run.model.wakeSuppressed, "400 ms tail after playback")
        run.send(HandsFreeInput.Mic(0f, 80, playing = false, quietForMs = 400))
        assertEquals(false, run.model.wakeSuppressed)
        run.send(HandsFreeInput.WakeDetected)
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
    }

    @Test
    fun theCaptureEndsAfterEightHundredMillisecondsOfSilenceAndIsUploadedWithTrimmedSilence() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch))).clear()
        run.frames(5) { speech() }
        run.frames(9) { silence() }
        assertEquals(HandsFreeMode.CAPTURING, run.mode, "720 ms of silence is not enough")
        run.send(silence())
        assertEquals(HandsFreeMode.TRIAGING, run.mode)
        val triage = run.all<HandsFreeEffect.Triage>().single()
        assertEquals(800 - 250, triage.trimSilenceMs, "trailing silence is trimmed to 250 ms")
        assertEquals(false, triage.withContext)
    }

    @Test
    fun theEndSilenceFollowsTheSetting() {
        val run = armed(AlbaHandsFreeSettings(endSilenceMs = 400)).send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        run.frames(4) { speech() }.frames(5) { silence() }
        assertEquals(HandsFreeMode.TRIAGING, run.mode)
    }

    @Test
    fun noSpeechAfterTheWakeEndsTheCaptureWithoutUploadingAnything() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch))).clear()
        run.frames(49) { silence() }
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
        run.send(silence(ms = 200))
        assertEquals(HandsFreeMode.ENDING, run.mode, "4 s with no speech")
        assertEquals(HandsFreeNotice.NO_SPEECH, run.model.view.notice)
        assertEquals(ChimeTone.SOFT, run.all<HandsFreeEffect.Chime>().single().tone)
        assertTrue(run.has<HandsFreeEffect.DiscardCapture>())
        assertTrue(run.all<HandsFreeEffect.Triage>().isEmpty())
    }

    @Test
    fun aBlipShorterThanTwoHundredMillisecondsIsNotSpeech() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        run.send(speech(ms = 80)).frames(60) { silence() }
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertEquals(HandsFreeNotice.NO_SPEECH, run.model.view.notice)
    }

    @Test
    fun aVeryLongCaptureIsCutAtFifteenSeconds() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        run.frames(200) { speech() }
        assertEquals(HandsFreeMode.TRIAGING, run.mode)
        assertEquals(1, run.all<HandsFreeEffect.Triage>().size)
    }

    @Test
    fun speculativePartialsGoEveryHalfSecondOnceTheTurnIsGrantedAndAtAPause() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch))).clear()
        run.frames(7) { speech() }
        assertEquals(1, run.all<HandsFreeEffect.SendPartial>().size, "after 500 ms")
        assertEquals(false, run.all<HandsFreeEffect.SendPartial>().single().pause)
        run.clear().frames(4) { silence() }
        val pause = run.all<HandsFreeEffect.SendPartial>().single()
        assertTrue(pause.pause, "a 300 ms pause sends at once, flagged")
        run.clear().frames(2) { silence() }
        assertTrue(run.all<HandsFreeEffect.SendPartial>().none { it.pause }, "the pause is sent once")
    }

    @Test
    fun noPartialsGoBeforeTheTurnIsGrantedOrWhenSpeculationIsOff() {
        val waiting = armed().send(HandsFreeInput.WakeDetected).clear()
        waiting.frames(10) { speech() }
        assertTrue(waiting.all<HandsFreeEffect.SendPartial>().isEmpty(), "nothing is uploaded before the lease answers")
        val off = armed(AlbaHandsFreeSettings(speculate = false)).send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Granted(epoch))).clear()
        off.frames(10) { speech() }
        assertTrue(off.all<HandsFreeEffect.SendPartial>().isEmpty())
    }

    @Test
    fun theUploadWaitsForTheTurnClaimWhenTheCaptureEndsFirst() {
        val run = armed().send(HandsFreeInput.WakeDetected).clear()
        run.frames(5) { speech() }.frames(10) { silence() }
        assertEquals(HandsFreeMode.TRIAGING, run.mode)
        assertTrue(run.all<HandsFreeEffect.Triage>().isEmpty(), "not uploaded before the claim")
        run.send(HandsFreeInput.TurnDone(TurnClaim.Granted(epoch)))
        assertEquals(1, run.all<HandsFreeEffect.Triage>().size)
    }

    // ---- denied turn (R18)

    @Test
    fun aDeniedTurnDiscardsTheCaptureSilentlyAndUploadsNothing() {
        val run = armed().send(HandsFreeInput.WakeDetected).clear()
        run.send(HandsFreeInput.TurnDone(TurnClaim.Denied(LeaseDenial.STANDBY)))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.DiscardCapture>())
        assertTrue(run.all<HandsFreeEffect.Chime>().isEmpty(), "no chime for a standby device")
        assertEquals(LeaseFocus.OTHER, run.model.view.focus)
        assertNull(run.model.view.epoch)
        run.frames(30) { speech() }
        assertTrue(run.all<HandsFreeEffect.Triage>().isEmpty())
        run.send(HandsFreeInput.Quiet)
        assertEquals(HandsFreeMode.ARMED, run.mode)
        assertEquals(HandsFreeNotice.STANDBY, run.model.view.notice)
    }

    @Test
    fun aDenialWithNobodyActiveAsksTheUserToPickADevice() {
        val run = armed().send(HandsFreeInput.WakeDetected, HandsFreeInput.TurnDone(TurnClaim.Denied(LeaseDenial.NO_ACTIVE_DEVICE)), HandsFreeInput.Quiet)
        assertEquals(HandsFreeNotice.NO_ACTIVE_DEVICE, run.model.view.notice)
        assertEquals(LeaseFocus.NONE, run.model.view.focus)
    }

    @Test
    fun aDenialAfterTheCaptureEndedStillUploadsNothing() {
        val run = armed().send(HandsFreeInput.WakeDetected).frames(5) { speech() }.frames(10) { silence() }.clear()
        run.send(HandsFreeInput.TurnDone(TurnClaim.Denied(LeaseDenial.STANDBY)))
        assertTrue(run.all<HandsFreeEffect.Triage>().isEmpty())
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun anUnreachableSidecarAtTheTurnClaimFallsBack() {
        val run = armed().send(HandsFreeInput.WakeDetected).clear()
        run.send(HandsFreeInput.TurnDone(TurnClaim.Unreachable(AlbaException(AlbaFailure.UNREACHABLE))))
        assertEquals(AlbaFallbackReason.SIDECAR_UNREACHABLE, run.all<HandsFreeEffect.Fallback>().single().reason)
        assertEquals(HandsFreeMode.OFF, run.mode)
    }

    // ---- triage routes

    @Test
    fun aDirectLookupRunsTheDirectAnswerThenOpensTheFollowUpWindow() {
        val run = armed().captured().clear()
        run.send(HandsFreeInput.TriageDone(direct()))
        assertEquals(HandsFreeMode.DIRECT, run.mode)
        assertEquals("j7", run.all<HandsFreeEffect.RunDirect>().single().response.job?.value)
        run.clear().send(HandsFreeInput.DirectDone(DirectOutcome.COMPLETED))
        assertEquals(HandsFreeMode.FOLLOWUP, run.mode)
        assertTrue(run.effects.isEmpty())
    }

    @Test
    fun withNoFollowUpWindowTheEngineRearmsRightAfterTheAnswer() {
        val run = armed(AlbaHandsFreeSettings(followUpS = 0)).captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.COMPLETED))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.AwaitQuiet>())
    }

    @Test
    fun aFailedDirectAnswerStillRearmsWithANotice() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.FAILED))
        assertEquals(HandsFreeNotice.DIRECT_FAILED, run.model.view.notice)
    }

    @Test
    fun aDirectAnswerThatLosesTheLeaseDropsTheEpochAndRearms() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.LEASE_LOST))
        assertNull(run.model.view.epoch)
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.AbortDirect>())
    }

    @Test
    fun anIgnoredRequestChimesSoftlyAndRearms() {
        val run = armed().captured().clear()
        run.send(HandsFreeInput.TriageDone(TriageResponse(route = "ignore", why = "not_addressed", lease = TriageLease(epoch))))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertEquals(ChimeTone.SOFT, run.all<HandsFreeEffect.Chime>().single().tone)
        assertEquals(HandsFreeNotice.IGNORED, run.model.view.notice)
        assertTrue(run.all<HandsFreeEffect.RunDirect>().isEmpty() && run.all<HandsFreeEffect.StartCall>().isEmpty())
    }

    @Test
    fun aBusyDecisionMeansAnotherDeviceOwnsItAndNothingIsSpoken() {
        val run = armed().captured().clear()
        run.send(HandsFreeInput.TriageDone(TriageResponse(route = "busy", why = "standby")))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertNull(run.model.view.epoch)
        assertEquals(LeaseFocus.OTHER, run.model.view.focus)
        assertTrue(run.all<HandsFreeEffect.Fallback>().isEmpty(), "busy is a lease loss, not a fallback")
    }

    @Test
    fun aTriageThatKeepsFailingFallsBackToTheCascade() {
        val error = armed().captured().clear().send(HandsFreeInput.TriageDone(TriageResponse(route = "error", error = "boom")))
        assertEquals(AlbaFallbackReason.TRIAGE_FAILED, error.all<HandsFreeEffect.Fallback>().single().reason)
        val unreachable = armed().captured().clear().send(HandsFreeInput.TriageFailed(AlbaFailure.UNREACHABLE))
        assertEquals(AlbaFallbackReason.SIDECAR_UNREACHABLE, unreachable.all<HandsFreeEffect.Fallback>().single().reason)
        val lost = armed().captured().clear().send(HandsFreeInput.TriageFailed(AlbaFailure.LEASE_LOST))
        assertTrue(lost.all<HandsFreeEffect.Fallback>().isEmpty())
        assertEquals(HandsFreeMode.ENDING, lost.mode)
    }

    // ---- wake -> escalate -> live

    @Test
    fun anEscalationOpensASeededCallThatTheHandshakeMakesLive() {
        val run = armed().captured().clear()
        run.send(HandsFreeInput.TriageDone(escalate()))
        assertEquals(HandsFreeMode.CONNECTING, run.mode)
        val start = run.all<HandsFreeEffect.StartCall>().single()
        assertEquals(TriageSeed.PREFILL, start.seed)
        assertEquals(CaptureOrigin.WAKE, start.origin)
        run.send(HandsFreeInput.CallConnected)
        assertEquals(HandsFreeMode.LIVE, run.mode)
    }

    @Test
    fun anEscalationWithoutSeedSupportAsksForAReplay() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate(seed = "replay")))
        assertEquals(TriageSeed.REPLAY, run.all<HandsFreeEffect.StartCall>().single().seed)
    }

    @Test
    fun talkLiveSelectsThisDeviceThenGoesStraightIntoACallWithNoTriage() {
        val run = armed().clear()
        run.send(HandsFreeInput.TalkLive)
        assertEquals(HandsFreeEffect.Select(SelectWhy.TALK_LIVE), run.all<HandsFreeEffect.Select>().single())
        run.clear().send(HandsFreeInput.SelectDone(LeaseEpoch(2)))
        assertEquals(HandsFreeMode.CONNECTING, run.mode)
        val start = run.all<HandsFreeEffect.StartCall>().single()
        assertNull(start.seed)
        assertNull(start.rid)
        assertEquals(LeaseEpoch(2), run.model.view.epoch)
    }

    @Test
    fun aCallThatEndsBeforeItsHandshakeFallsBackToTheCascade() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate())).clear()
        run.send(HandsFreeInput.CallEnded(CallEnd(CallEndCause.FAILED_BEFORE_HANDSHAKE)))
        assertEquals(AlbaFallbackReason.CALL_FAILED_BEFORE_HANDSHAKE, run.all<HandsFreeEffect.Fallback>().single().reason)
        assertEquals(HandsFreeMode.OFF, run.mode)
    }

    @Test
    fun aFencedCallDropsTheLeaseWithoutAFallbackAndReturnsToArmed() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected).clear()
        run.send(HandsFreeInput.CallEnded(CallEnd(CausedBy4409, 4409)))
        assertNull(run.model.view.epoch)
        assertEquals(LeaseFocus.OTHER, run.model.view.focus)
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.all<HandsFreeEffect.Fallback>().isEmpty())
    }

    @Test
    fun aServerEndedCallRearmsAndABusyServerFallsBack() {
        val ended = armed().captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected).clear()
            .send(HandsFreeInput.CallEnded(CallEnd(CallEndCause.SERVER_CLOSED)))
        assertEquals(HandsFreeMode.ENDING, ended.mode)
        val busy = armed().captured().send(HandsFreeInput.TriageDone(escalate())).clear()
            .send(HandsFreeInput.CallEnded(CallEnd(CallEndCause.BUSY)))
        assertEquals(AlbaFallbackReason.CALL_BUSY, busy.all<HandsFreeEffect.Fallback>().single().reason)
    }

    // ---- follow-up

    @Test
    fun speechInsideTheFollowUpWindowStartsACaptureWithContextAndWithoutTheWakeWord() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.COMPLETED)).clear()
        run.frames(10) { silence() }
        assertEquals(HandsFreeMode.FOLLOWUP, run.mode, "0.8 s of quiet does not close the window")
        run.send(speech())
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
        val start = run.all<HandsFreeEffect.StartCapture>().single()
        assertEquals(CaptureOrigin.FOLLOWUP, start.origin)
        assertEquals(300, start.prerollMs)
        assertEquals(ChimeTone.UP, run.all<HandsFreeEffect.Chime>().single().tone)
        assertTrue(run.has<HandsFreeEffect.ClaimTurn>())
        run.send(HandsFreeInput.TurnDone(TurnClaim.Granted(epoch))).frames(2) { speech() }.frames(10) { silence() }
        assertTrue(run.all<HandsFreeEffect.Triage>().single().withContext, "a follow-up carries the previous exchange")
    }

    @Test
    fun theFollowUpWindowClosesAfterFiveSecondsAndTheEngineRearms() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.COMPLETED)).clear()
        run.frames(62) { silence() }
        assertEquals(HandsFreeMode.FOLLOWUP, run.mode, "4.96 s")
        run.send(silence())
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.AwaitQuiet>())
    }

    @Test
    fun theFollowUpWindowLengthFollowsTheSetting() {
        val run = armed(AlbaHandsFreeSettings(followUpS = 2)).captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.COMPLETED))
        run.frames(26) { silence() }
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun theFollowUpListenerIgnoresAlbasOwnVoice() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct()), HandsFreeInput.DirectDone(DirectOutcome.COMPLETED)).clear()
        run.send(HandsFreeInput.Mic(0.5f, 80, playing = true))
        run.send(HandsFreeInput.Mic(0.5f, 80, playing = false, quietForMs = 100))
        assertEquals(HandsFreeMode.FOLLOWUP, run.mode, "her own audio and its 300 ms tail never start a follow-up")
    }

    // ---- cancel

    @Test
    fun endNowDuringACaptureDiscardsItAndRearms() {
        val run = armed().send(HandsFreeInput.WakeDetected).clear()
        run.send(HandsFreeInput.EndNow)
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.DiscardCapture>())
        assertTrue(run.has<HandsFreeEffect.AbortDirect>())
        assertEquals(epoch, run.model.view.epoch, "hands-free stays the active device")
    }

    @Test
    fun endNowDuringADirectAnswerClosesTheSpeechStream() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(direct())).clear()
        run.send(HandsFreeInput.EndNow)
        assertTrue(run.has<HandsFreeEffect.AbortDirect>(), "closing the stream is what cancels the job (R17)")
        assertTrue(run.has<HandsFreeEffect.StopTts>())
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun endNowDuringACallEndsIt() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected).clear()
        run.send(HandsFreeInput.EndNow)
        assertEquals(EndCallWhy.USER_END, run.all<HandsFreeEffect.EndCall>().single().why)
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun endNowWhileJustArmedDoesNothing() {
        val run = armed()
        run.send(HandsFreeInput.EndNow)
        assertEquals(HandsFreeMode.ARMED, run.mode)
        assertTrue(run.effects.isEmpty())
    }

    // ---- manual starts

    @Test
    fun tapToAskTakesOverTheDeviceAndChimesAtOnce() {
        val run = armed().clear()
        run.send(HandsFreeInput.TapToAsk(takeover = true))
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
        assertEquals(ChimeTone.UP, run.all<HandsFreeEffect.Chime>().single().tone)
        assertEquals(SelectWhy.TAP, run.all<HandsFreeEffect.Select>().single().why)
        assertTrue(run.all<HandsFreeEffect.ClaimTurn>().isEmpty())
        run.send(HandsFreeInput.SelectDone(LeaseEpoch(2)), speech(), speech(), speech()).frames(10) { silence() }
        assertTrue(run.all<HandsFreeEffect.Triage>().single().takeover, "a tap's triage asks to take over")
    }

    @Test
    fun aTapThatCannotSelectTheDeviceDiscardsTheCapture() {
        val run = armed().send(HandsFreeInput.TapToAsk(true)).clear()
        run.send(HandsFreeInput.SelectDone(null))
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertTrue(run.has<HandsFreeEffect.DiscardCapture>())
    }

    @Test
    fun tapToAskWithHandsFreeOffStartsTheMicrophoneThenCaptures() {
        val run = run()
        run.send(HandsFreeInput.TapToAsk(true))
        assertEquals(HandsFreeEffect.OpenAudio(needWake = false), run.effects.single())
        run.clear().send(HandsFreeInput.AudioReady)
        assertEquals(HandsFreeMode.CAPTURING, run.mode)
    }

    @Test
    fun afterAManualTurnWithHandsFreeOffTheLeaseAndMicrophoneAreGivenBack() {
        val run = run().send(HandsFreeInput.TapToAsk(true), HandsFreeInput.AudioReady, HandsFreeInput.SelectDone(epoch))
        run.frames(3) { speech() }.frames(10) { silence() }
        run.send(HandsFreeInput.TriageDone(TriageResponse(route = "ignore", lease = TriageLease(epoch)))).clear()
        assertTrue(run.has<HandsFreeEffect.ReleaseLease>())
        run.clear().send(HandsFreeInput.Quiet)
        assertEquals(HandsFreeMode.OFF, run.mode)
        assertTrue(run.has<HandsFreeEffect.CloseAudio>())
    }

    // ---- lease loss

    @Test
    fun losingTheLeaseMidCallEndsTheCallAndGoesToStandby() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected).clear()
        run.send(HandsFreeInput.LeaseLost(LeaseLossReason.TAKEN_OVER))
        assertEquals(EndCallWhy.LEASE_LOST, run.all<HandsFreeEffect.EndCall>().single().why)
        assertEquals(LeaseFocus.OTHER, run.model.view.focus)
        assertEquals(HandsFreeNotice.TAKEN_OVER, run.model.view.notice)
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun losingTheLeaseWhileArmedLeavesTheEngineArmedWithoutTheEpoch() {
        val run = armed()
        run.send(HandsFreeInput.LeaseLost(LeaseLossReason.EXPIRED))
        assertEquals(HandsFreeNotice.LEASE_EXPIRED, run.model.view.notice)
        assertNull(run.model.view.epoch)
        run.send(HandsFreeInput.Quiet)
        assertEquals(HandsFreeMode.ARMED, run.mode)
    }

    @Test
    fun aReleaseIsNotALoss() {
        val run = armed()
        run.send(HandsFreeInput.LeaseLost(LeaseLossReason.RELEASED))
        assertEquals(epoch, run.model.view.epoch)
    }

    // ---- live call: idle end and auto end

    private fun live(settings: AlbaHandsFreeSettings = AlbaHandsFreeSettings.Defaults): Run =
        armed(settings).captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected, HandsFreeInput.MicGateOpened).clear()

    @Test
    fun aCallWithNoActivityEndsAfterTwentySecondsAndCountsDownTheLastFive() {
        val run = live()
        run.frames(14 * 12) { silence(ms = 83) }
        assertNull(run.model.view.idleLeftS, "no countdown before the last five seconds")
        run.frames(5 * 12) { silence(ms = 83) }
        assertTrue(run.model.view.idleLeftS != null, "the countdown shows in the last five seconds")
        run.frames(2 * 12) { silence(ms = 83) }
        assertEquals(HandsFreeMode.ENDING, run.mode)
        assertEquals(EndCallWhy.IDLE, run.all<HandsFreeEffect.EndCall>().single().why)
    }

    @Test
    fun speechAlbasVoiceAndPendingWorkAllResetTheIdleTimer() {
        val run = live(AlbaHandsFreeSettings(autoEnd = false))
        run.frames(15 * 12) { silence(ms = 83) }
        run.send(speech(ms = 83)).frames(15 * 12) { silence(ms = 83) }
        assertEquals(HandsFreeMode.LIVE, run.mode, "the user's speech restarted the 20 s")
        run.frames(2 * 12) { silence(ms = 83, albaTalking = true) }.frames(15 * 12) { silence(ms = 83) }
        assertEquals(HandsFreeMode.LIVE, run.mode, "Alba talking counts as activity")
        run.send(HandsFreeInput.HelperPending(1)).frames(40 * 12) { silence(ms = 83) }
        assertEquals(HandsFreeMode.LIVE, run.mode, "a lookup in flight keeps the call open")
        run.send(HandsFreeInput.HelperPending(0)).frames(21 * 12) { silence(ms = 83) }
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    /** The user says a short sentence; the classifier is asked once the utterance is over. */
    private fun Run.userSays(speechFrames: Int = 8) = apply {
        frames(speechFrames) { speech() }
        frames(9) { silence() }
    }

    @Test
    fun aFinishedUtteranceIsSentToTheClassifierOnce() {
        val run = live().userSays()
        val classify = run.all<HandsFreeEffect.ClassifyUtterance>().single()
        assertEquals(1, classify.seq)
        assertTrue(classify.durationMs >= 8 * 80)
    }

    @Test
    fun aVeryShortUtteranceIsNotClassified() {
        val run = live().userSays(speechFrames = 2)
        assertTrue(run.all<HandsFreeEffect.ClassifyUtterance>().isEmpty())
    }

    @Test
    fun theLastThingAlbaSaidTravelsWithTheClassification() {
        val run = live().send(HandsFreeInput.AlbaSaid(AlbaText("See you ")), HandsFreeInput.AlbaSaid(AlbaText("later.")))
        run.userSays()
        assertEquals("See you later.", run.all<HandsFreeEffect.ClassifyUtterance>().single().assistantLast.value)
    }

    private fun Run.goodbye(ending: Double = 0.95, question: Boolean = false): Run = apply {
        userSays()
        send(HandsFreeInput.UtteranceClassified(1, ending, question, 3))
    }

    @Test
    fun aConfidentGoodbyeStartsTheGraceWindowOnlyAfterTwelveHundredMilliseconds() {
        val run = live().goodbye()
        run.frames(5) { silence() }
        assertEquals(false, run.model.view.closing, "400 ms after the goodbye: Alba gets a moment to answer")
        run.frames(10) { silence() }
        assertTrue(run.model.view.closing)
        assertEquals(HandsFreeNotice.ENDING_SOON, run.model.view.notice)
        assertEquals(HandsFreeMode.LIVE, run.mode)
    }

    @Test
    fun theCallEndsOneAndThreeQuartersSecondsAfterTheGraceWindowOpens() {
        val run = live().goodbye().frames(15) { silence() }
        assertTrue(run.model.view.closing)
        run.clear().frames(21) { silence() }
        assertEquals(HandsFreeMode.LIVE, run.mode, "1.68 s into the grace window")
        run.frames(2) { silence() }
        assertEquals(HandsFreeMode.ENDING, run.mode)
        val report = run.all<HandsFreeEffect.ReportAutoEnd>().single()
        assertEquals(AutoEndKind.ENDED, report.kind)
        assertEquals("conversation_over", report.reason)
        assertEquals(EndCallWhy.CONVERSATION_OVER, run.all<HandsFreeEffect.EndCall>().single().why)
    }

    @Test
    fun anUncertainClassificationNeverEndsTheCall() {
        val run = live().goodbye(ending = 0.5).frames(60) { silence() }
        assertEquals(false, run.model.view.closing)
        assertEquals(HandsFreeMode.LIVE, run.mode)
    }

    @Test
    fun theThresholdFollowsTheSetting() {
        val run = live(AlbaHandsFreeSettings(autoEndThreshold = 0.6)).goodbye(ending = 0.65).frames(15) { silence() }
        assertTrue(run.model.view.closing)
    }

    @Test
    fun aQuestionFromTheUserNeverEndsTheCall() {
        val run = live().goodbye(question = true).frames(60) { silence() }
        assertEquals(false, run.model.view.closing)
    }

    @Test
    fun aQuestionFromAlbaNeverEndsTheCall() {
        val run = live().send(HandsFreeInput.AlbaSaid(AlbaText("Anything else?")))
        run.goodbye().frames(60) { silence() }
        assertEquals(false, run.model.view.closing)
    }

    @Test
    fun pendingWorkOrAlbaStillSpeakingHoldsBackTheGraceWindow() {
        val pending = live().send(HandsFreeInput.HelperPending(1)).goodbye().frames(40) { silence() }
        assertEquals(false, pending.model.view.closing, "never over pending work")
        val talking = live().goodbye().frames(40) { silence(albaAudible = true, albaTalking = true) }
        assertEquals(false, talking.model.view.closing, "never over Alba's speech")
    }

    @Test
    fun aGoodbyeInAlbasReplyRelaxesTheThresholdByFifteenPoints() {
        val run = live().send(HandsFreeInput.AlbaSaid(AlbaText("Take care.")))
        run.goodbye(ending = 0.7).frames(15) { silence() }
        assertTrue(run.model.view.closing, "0.7 >= 0.8 - 0.15 once Alba said goodbye")
    }

    @Test
    fun speechDuringTheGraceWindowCancelsItAndReportsIt() {
        val run = live().goodbye().frames(15) { silence() }
        assertTrue(run.model.view.closing)
        run.clear().frames(3) { speech() }
        assertEquals(false, run.model.view.closing)
        val report = run.all<HandsFreeEffect.ReportAutoEnd>().single()
        assertEquals(AutoEndKind.CANCELLED, report.kind)
        assertEquals("user_spoke", report.reason)
        run.frames(60) { silence() }
        assertEquals(HandsFreeMode.LIVE, run.mode, "the cancelled verdict is forgotten")
    }

    @Test
    fun aTapKeepsTheCallGoing() {
        val run = live().goodbye().frames(15) { silence() }.clear()
        run.send(HandsFreeInput.KeepTalking)
        assertEquals(false, run.model.view.closing)
        assertEquals("tap", run.all<HandsFreeEffect.ReportAutoEnd>().single().reason)
        assertEquals(AutoEndKind.CANCELLED, run.all<HandsFreeEffect.ReportAutoEnd>().single().kind)
    }

    @Test
    fun aKeepTalkingTapWithNoGraceWindowChangesNothing() {
        val run = live()
        run.send(HandsFreeInput.KeepTalking)
        assertTrue(run.effects.isEmpty())
    }

    @Test
    fun albaSpeakingDuringTheGraceWindowRestartsItsClock() {
        val run = live().goodbye().frames(15) { silence() }
        run.frames(30) { silence(albaAudible = true, albaTalking = true) }
        assertEquals(HandsFreeMode.LIVE, run.mode, "she kept talking, the grace window waits for her")
        run.frames(23) { silence() }
        assertEquals(HandsFreeMode.ENDING, run.mode)
    }

    @Test
    fun aStaleClassificationIsDroppedWhenTheUserKeptTalking() {
        val run = live().userSays()
        run.frames(5) { speech() }
        run.send(HandsFreeInput.UtteranceClassified(1, 0.99, false, 3))
        run.frames(30) { silence() }
        assertEquals(false, run.model.view.closing)
    }

    @Test
    fun autoEndOffNeverClassifiesOrEnds() {
        val run = live(AlbaHandsFreeSettings(autoEnd = false)).userSays().frames(60) { silence() }
        assertTrue(run.all<HandsFreeEffect.ClassifyUtterance>().isEmpty())
        assertEquals(HandsFreeMode.LIVE, run.mode)
    }

    @Test
    fun theAutoEndWaitsForTheMicGate() {
        val run = armed().captured().send(HandsFreeInput.TriageDone(escalate()), HandsFreeInput.CallConnected).clear()
        run.userSays()
        assertTrue(run.all<HandsFreeEffect.ClassifyUtterance>().isEmpty(), "the user's speech is not yet reaching the model")
    }

    // ---- settings

    @Test
    fun defaultsMirrorThePrototype() {
        val d = AlbaHandsFreeSettings.Defaults
        assertEquals(AlbaWakePhrases.all.first().id, d.wakePhrase)
        assertEquals(0.5f, d.threshold)
        assertEquals(350, d.prerollMs)
        assertEquals(800, d.endSilenceMs)
        assertEquals(4, d.noSpeechS)
        assertEquals(20, d.idleEndS)
        assertEquals(5, d.followUpS)
        assertTrue(d.chime && d.autoEnd && d.speculate)
        assertEquals(0.8, d.autoEndThreshold)
        assertEquals(1, d.framesAbove)
    }

    @Test
    fun theWakeCatalogueKeepsTheTunedThresholdsAndLicences() {
        assertEquals(0.8f, AlbaWakePhrases.find(AlbaWakePhraseId("hey_alba.onnx"))?.threshold)
        assertEquals(9, AlbaWakePhrases.all.size)
        assertEquals(listOf("alexa_v1.onnx"), AlbaWakePhrases.all.filter { it.commercialUse }.map { it.id.value })
    }

    @Test
    fun validatedForcesEveryValueIntoRange() {
        val bad = AlbaHandsFreeSettings(threshold = 4f, framesAbove = 0, prerollMs = -1, endSilenceMs = 1, noSpeechS = 0, idleEndS = -3, followUpS = -1, autoEndThreshold = 2.0)
        val fixed = bad.validated()
        assertEquals(1f, fixed.threshold)
        assertEquals(1, fixed.framesAbove)
        assertEquals(0, fixed.prerollMs)
        assertEquals(200, fixed.endSilenceMs)
        assertEquals(1, fixed.noSpeechS)
        assertEquals(1, fixed.idleEndS)
        assertEquals(0, fixed.followUpS)
        assertEquals(1.0, fixed.autoEndThreshold)
    }

    @Test
    fun settingsChangedTakesEffectOnTheNextTurn() {
        val run = armed().send(HandsFreeInput.SettingsChanged(AlbaHandsFreeSettings(prerollMs = 500)))
        run.send(HandsFreeInput.WakeDetected)
        assertEquals(500, run.all<HandsFreeEffect.StartCapture>().single().prerollMs)
    }

    @Test
    fun everyTriageRequestIdIsUniqueAndNonBlank() {
        val run = armed()
        val ids = mutableSetOf<String>()
        repeat(3) {
            run.send(HandsFreeInput.WakeDetected)
            ids += run.all<HandsFreeEffect.StartCapture>().last().rid.value
            run.send(HandsFreeInput.EndNow, HandsFreeInput.Quiet)
        }
        assertEquals(3, ids.size)
    }

    private companion object {
        val CausedBy4409 = CallEndCause.FENCED
    }
}
