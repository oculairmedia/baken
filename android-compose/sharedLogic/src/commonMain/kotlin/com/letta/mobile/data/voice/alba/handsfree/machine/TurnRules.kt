package com.letta.mobile.data.voice.alba.handsfree.machine

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeMode
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeNotice
import com.letta.mobile.data.voice.alba.handsfree.effect.CaptureOrigin
import com.letta.mobile.data.voice.alba.handsfree.effect.ChimeTone
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.effect.SelectWhy
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.lease.TurnClaim
import com.letta.mobile.data.voice.alba.wire.LeaseDenial
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRoute

/** Wake, capture, the turn claim and triage: one utterance from the wake word to its route. */
internal object TurnRules {
    private const val MIN_SPEECH_MS = 200
    private const val PAUSE_MS = 300
    private const val PARTIAL_EVERY_MS = 500
    private const val MAX_CAPTURE_MS = 15_000
    private const val WAKE_TAIL_MS = 400
    private const val FOLLOWUP_TAIL_MS = 300
    private const val FOLLOWUP_PREROLL_MS = 300
    private const val KEEP_SILENCE_MS = 250
    private const val FLOOR_FAST = 0.9f
    private const val FLOOR_SLOW = 0.998f
    private const val MIN_FLOOR = 0.001f
    private const val NOISE_MULTIPLIER = 3f

    fun on(model: HandsFreeModel, input: HandsFreeInput): HandsFreeStep = when (input) {
        HandsFreeInput.WakeDetected -> wake(model)
        is HandsFreeInput.TapToAsk -> tap(model, input.takeover)
        is HandsFreeInput.TurnDone -> turnDone(model, input.claim)
        is HandsFreeInput.TriageDone -> triageDone(model, input.response)
        is HandsFreeInput.TriageFailed -> triageFailed(model, input.failure)
        else -> HandsFreeStep(model)
    }

    // ---- frames

    /** The wake detector's gate (R5) and the room's loudness; a wake itself arrives as an input. */
    fun armedFrame(model: HandsFreeModel, input: HandsFreeInput.Mic): HandsFreeStep {
        val floor = model.noiseFloor
        val next = when {
            input.level < floor -> maxOf(MIN_FLOOR, floor * FLOOR_FAST + input.level * (1 - FLOOR_FAST))
            input.level < floor * NOISE_MULTIPLIER -> floor * FLOOR_SLOW + input.level * (1 - FLOOR_SLOW)
            else -> floor
        }
        val suppressed = input.playing || input.quietForMs < WAKE_TAIL_MS
        return HandsFreeStep(model.copy(noiseFloor = next, wakeSuppressed = suppressed))
    }

    fun followUpFrame(model: HandsFreeModel, input: HandsFreeInput.Mic): HandsFreeStep {
        val elapsed = model.followElapsedMs + input.ms
        if (elapsed > model.settings.followUpS * MS_PER_SECOND) return LifecycleRules.rearm(model, emptyList())
        val speaking = input.level > model.speechThreshold && !input.playing && input.quietForMs > FOLLOWUP_TAIL_MS
        if (!speaking) return HandsFreeStep(model.copy(followElapsedMs = elapsed))
        val begun = LifecycleRules.beginCapture(
            model.copy(followElapsedMs = 0), CaptureOrigin.FOLLOWUP, FOLLOWUP_PREROLL_MS, Claim.PENDING,
            listOf(HandsFreeEffect.Chime(ChimeTone.UP), HandsFreeEffect.ClaimTurn),
        )
        return captureFrame(begun.model, input).let { HandsFreeStep(it.model, begun.effects + it.effects) }
    }

    fun captureFrame(model: HandsFreeModel, input: HandsFreeInput.Mic): HandsFreeStep {
        val capture = model.capture ?: return HandsFreeStep(model)
        val speaking = input.level > model.speechThreshold
        val speech = if (speaking) capture.speechMs + input.ms else capture.speechMs
        val updated = capture.copy(
            audioMs = capture.audioMs + input.ms,
            elapsedMs = capture.elapsedMs + input.ms,
            speechMs = speech,
            silenceMs = if (speaking) 0 else capture.silenceMs + input.ms,
            heard = capture.heard || (speaking && speech >= MIN_SPEECH_MS),
            pauseSent = if (speaking) false else capture.pauseSent,
        )
        val framed = model.copy(capture = updated)
        return when {
            !updated.heard && updated.elapsedMs > model.settings.noSpeechS * MS_PER_SECOND -> noSpeech(framed)
            (updated.heard && updated.silenceMs >= model.settings.endSilenceMs) || updated.audioMs >= MAX_CAPTURE_MS -> finishCapture(framed)
            else -> speculate(framed)
        }
    }

    private fun speculate(model: HandsFreeModel): HandsFreeStep {
        val capture = checkNotNull(model.capture)
        if (!model.settings.speculate || model.claim != Claim.GRANTED) return HandsFreeStep(model)
        val pause = capture.heard && !capture.pauseSent && capture.silenceMs >= PAUSE_MS && capture.silenceMs < model.settings.endSilenceMs
        return when {
            pause -> HandsFreeStep(
                model.copy(capture = capture.copy(pauseSent = true, lastPartialAtMs = capture.elapsedMs)),
                listOf(HandsFreeEffect.SendPartial(capture.rid, pause = true)),
            )
            capture.elapsedMs - capture.lastPartialAtMs >= PARTIAL_EVERY_MS -> HandsFreeStep(
                model.copy(capture = capture.copy(lastPartialAtMs = capture.elapsedMs)),
                listOf(HandsFreeEffect.SendPartial(capture.rid, pause = false)),
            )
            else -> HandsFreeStep(model)
        }
    }

    private fun noSpeech(model: HandsFreeModel): HandsFreeStep = LifecycleRules.rearm(
        model.withView { copy(notice = HandsFreeNotice.NO_SPEECH) },
        listOf(HandsFreeEffect.Chime(ChimeTone.SOFT), HandsFreeEffect.DiscardCapture),
    )

    private fun finishCapture(model: HandsFreeModel): HandsFreeStep {
        val capture = checkNotNull(model.capture)
        val waiting = model.withView { copy(mode = HandsFreeMode.TRIAGING) }
        if (model.claim != Claim.GRANTED) return HandsFreeStep(waiting.copy(capture = capture.copy(finished = true)))
        return HandsFreeStep(waiting.copy(capture = capture.copy(finished = true)), listOf(triage(waiting, capture)))
    }

    private fun triage(model: HandsFreeModel, capture: CaptureState): HandsFreeEffect.Triage = HandsFreeEffect.Triage(
        rid = capture.rid,
        takeover = capture.origin == CaptureOrigin.TAP && model.takeoverNext,
        trimSilenceMs = maxOf(0, capture.silenceMs - KEEP_SILENCE_MS),
        withContext = capture.origin == CaptureOrigin.FOLLOWUP,
    )

    // ---- starts

    private fun wake(model: HandsFreeModel): HandsFreeStep {
        if (model.mode != HandsFreeMode.ARMED || model.wakeSuppressed) return HandsFreeStep(model)
        return LifecycleRules.beginCapture(model, CaptureOrigin.WAKE, model.settings.prerollMs, Claim.PENDING, listOf(HandsFreeEffect.ClaimTurn))
    }

    private fun tap(model: HandsFreeModel, takeover: Boolean): HandsFreeStep = when (model.mode) {
        HandsFreeMode.OFF -> HandsFreeStep(
            model.withView { copy(mode = HandsFreeMode.ARMING) }.copy(pending = PendingStart.Tap(takeover)),
            listOf(HandsFreeEffect.OpenAudio(needWake = false)),
        )
        HandsFreeMode.ARMED, HandsFreeMode.FOLLOWUP -> startTap(model, takeover)
        else -> HandsFreeStep(model)
    }

    /** Capture and, in parallel, either select this device (a tap takes over) or claim the turn. */
    fun startTap(model: HandsFreeModel, takeover: Boolean): HandsFreeStep {
        val base = model.copy(takeoverNext = takeover)
        return if (takeover) {
            val begun = LifecycleRules.beginCapture(
                base.copy(selecting = SelectWhy.TAP), CaptureOrigin.TAP, base.settings.prerollMs, Claim.PENDING,
                listOf(HandsFreeEffect.Chime(ChimeTone.UP), HandsFreeEffect.Select(SelectWhy.TAP)),
            )
            begun
        } else {
            LifecycleRules.beginCapture(base, CaptureOrigin.TAP, base.settings.prerollMs, Claim.PENDING, listOf(HandsFreeEffect.ClaimTurn))
        }
    }

    // ---- the turn claim

    /** The result of selecting this device for a tapped turn. */
    fun claimResult(model: HandsFreeModel, epoch: LeaseEpoch?, focus: LeaseFocus): HandsFreeStep {
        if (model.mode != HandsFreeMode.CAPTURING && model.mode != HandsFreeMode.TRIAGING) {
            return HandsFreeStep(if (epoch != null) LifecycleRules.holding(model, epoch) else model)
        }
        if (epoch == null) return deny(model, focus, HandsFreeNotice.SELECT_FAILED)
        return granted(LifecycleRules.holding(model, epoch), chime = false)
    }

    private fun turnDone(model: HandsFreeModel, claim: TurnClaim): HandsFreeStep {
        val active = model.mode == HandsFreeMode.CAPTURING || model.mode == HandsFreeMode.TRIAGING
        return when (claim) {
            is TurnClaim.Granted -> {
                val held = LifecycleRules.holding(model, claim.epoch)
                if (active && model.claim == Claim.PENDING) granted(held, chime = model.capture?.origin == CaptureOrigin.WAKE) else HandsFreeStep(held)
            }
            is TurnClaim.Denied -> if (active) deny(model, focusOf(claim.reason), noticeOf(claim.reason)) else HandsFreeStep(model)
            is TurnClaim.Unreachable -> if (active) LifecycleRules.fallback(model, AlbaFallbackReason.SIDECAR_UNREACHABLE) else HandsFreeStep(model)
        }
    }

    private fun granted(model: HandsFreeModel, chime: Boolean): HandsFreeStep {
        val capture = model.capture ?: return HandsFreeStep(model)
        val claimed = model.copy(claim = Claim.GRANTED)
        val tone = listOfNotNull(HandsFreeEffect.Chime(ChimeTone.UP).takeIf { chime && model.mode == HandsFreeMode.CAPTURING })
        if (!capture.finished) return HandsFreeStep(claimed, tone)
        return HandsFreeStep(claimed, tone + triage(claimed, capture))
    }

    /** Not this device's turn: the capture is discarded silently and nothing is uploaded (R18). */
    private fun deny(model: HandsFreeModel, focus: LeaseFocus, notice: HandsFreeNotice): HandsFreeStep {
        val dropped = model.withView { copy(epoch = null, focus = focus, notice = notice) }
        return LifecycleRules.rearm(dropped, listOf(HandsFreeEffect.DiscardCapture, HandsFreeEffect.AbortDirect))
    }

    private fun focusOf(reason: LeaseDenial): LeaseFocus = when (reason) {
        LeaseDenial.STANDBY -> LeaseFocus.OTHER
        LeaseDenial.NO_ACTIVE_DEVICE, LeaseDenial.UNKNOWN -> LeaseFocus.NONE
    }

    private fun noticeOf(reason: LeaseDenial): HandsFreeNotice = when (reason) {
        LeaseDenial.STANDBY, LeaseDenial.UNKNOWN -> HandsFreeNotice.STANDBY
        LeaseDenial.NO_ACTIVE_DEVICE -> HandsFreeNotice.NO_ACTIVE_DEVICE
    }

    // ---- triage

    private fun triageDone(model: HandsFreeModel, response: TriageResponse): HandsFreeStep {
        if (model.mode != HandsFreeMode.TRIAGING) return HandsFreeStep(model)
        val held = response.lease?.epoch?.let { LifecycleRules.holding(model, it) } ?: model
        return when (response.routeKind) {
            TriageRoute.BUSY -> busy(held, response)
            TriageRoute.IGNORE -> LifecycleRules.rearm(
                held.withView { copy(notice = HandsFreeNotice.IGNORED) },
                listOf(HandsFreeEffect.Chime(ChimeTone.SOFT)),
            )
            TriageRoute.DIRECT -> HandsFreeStep(
                held.copy(capture = null).withView { copy(mode = HandsFreeMode.DIRECT) },
                listOf(HandsFreeEffect.RunDirect(response)),
            )
            TriageRoute.ESCALATE -> escalate(held, response)
            TriageRoute.ERROR, TriageRoute.UNKNOWN -> LifecycleRules.fallback(held, AlbaFallbackReason.TRIAGE_FAILED)
        }
    }

    /** Another device has the conversation (or this one lost it while routing): nothing was dispatched here. */
    private fun busy(model: HandsFreeModel, response: TriageResponse): HandsFreeStep {
        val standby = response.why == WHY_STANDBY
        val dropped = model.withView {
            copy(
                epoch = null,
                focus = if (standby) LeaseFocus.OTHER else LeaseFocus.NONE,
                notice = if (standby) HandsFreeNotice.STANDBY else HandsFreeNotice.LEASE_EXPIRED,
            )
        }
        return LifecycleRules.rearm(dropped, listOf(HandsFreeEffect.DiscardCapture))
    }

    private fun escalate(model: HandsFreeModel, response: TriageResponse): HandsFreeStep {
        val capture = checkNotNull(model.capture)
        val connecting = model.copy(capture = null).withView { copy(mode = HandsFreeMode.CONNECTING) }
        return HandsFreeStep(connecting, listOf(HandsFreeEffect.StartCall(capture.origin, response.seedKind, capture.rid)))
    }

    private fun triageFailed(model: HandsFreeModel, failure: AlbaFailure): HandsFreeStep {
        if (model.mode != HandsFreeMode.TRIAGING) return HandsFreeStep(model)
        return when (failure) {
            AlbaFailure.LEASE_LOST -> busy(model, TriageResponse(route = "busy", why = "lost_lease"))
            AlbaFailure.UNREACHABLE, AlbaFailure.TIMED_OUT -> LifecycleRules.fallback(model, AlbaFallbackReason.SIDECAR_UNREACHABLE)
            AlbaFailure.NOT_FOUND, AlbaFailure.REJECTED, AlbaFailure.SERVER_ERROR, AlbaFailure.BAD_RESPONSE ->
                LifecycleRules.fallback(model, AlbaFallbackReason.TRIAGE_FAILED)
        }
    }

    private const val MS_PER_SECOND = 1000
    private const val WHY_STANDBY = "standby"
}
