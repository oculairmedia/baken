package com.letta.mobile.data.voice.alba.handsfree.machine

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeMode
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeNotice
import com.letta.mobile.data.voice.alba.handsfree.effect.CaptureOrigin
import com.letta.mobile.data.voice.alba.handsfree.effect.ChimeTone
import com.letta.mobile.data.voice.alba.handsfree.effect.EndCallWhy
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.effect.SelectWhy
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.lease.LeaseLossReason
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import com.letta.mobile.data.voice.alba.wire.TriageRid

/** Arming, disarming, the device lease, rearming and fallback: the engine's life outside a turn. */
internal object LifecycleRules {
    fun on(model: HandsFreeModel, input: HandsFreeInput): HandsFreeStep = when (input) {
        HandsFreeInput.Arm -> arm(model)
        HandsFreeInput.Disarm -> disarm(model)
        HandsFreeInput.TalkLive -> talkLive(model)
        HandsFreeInput.EndNow -> endNow(model)
        HandsFreeInput.AudioReady -> audioReady(model)
        HandsFreeInput.AudioFailed -> audioFailed(model)
        is HandsFreeInput.SelectDone -> selectDone(model, input)
        is HandsFreeInput.LeaseLost -> leaseLost(model, input.reason)
        HandsFreeInput.Quiet -> quiet(model)
        else -> HandsFreeStep(model)
    }

    private fun arm(model: HandsFreeModel): HandsFreeStep = when {
        model.mode == HandsFreeMode.OFF -> HandsFreeStep(
            model.withView { copy(mode = HandsFreeMode.ARMING, handsFree = true, notice = null) },
            listOf(HandsFreeEffect.OpenAudio(needWake = true)),
        )
        model.view.handsFree -> HandsFreeStep(model)
        else -> HandsFreeStep(
            model.withView { copy(handsFree = true) }.copy(selecting = model.selecting ?: SelectWhy.ARM),
            if (model.selecting == null) listOf(HandsFreeEffect.Select(SelectWhy.ARM)) else emptyList(),
        )
    }

    private fun disarm(model: HandsFreeModel): HandsFreeStep {
        val effects = buildList {
            if (model.view.epoch != null) add(HandsFreeEffect.ReleaseLease)
            add(HandsFreeEffect.AbortDirect)
            if (model.mode == HandsFreeMode.LIVE || model.mode == HandsFreeMode.CONNECTING) add(HandsFreeEffect.EndCall(EndCallWhy.DISARM))
            add(HandsFreeEffect.StopTts)
            add(HandsFreeEffect.CloseAudio)
            add(HandsFreeEffect.ResetWake)
        }
        return HandsFreeStep(stopped(model), effects)
    }

    /** A model back at rest: no turn, no lease, the microphone gone; settings and counters kept. */
    fun stopped(model: HandsFreeModel, notice: HandsFreeNotice? = null): HandsFreeModel = model.copy(
        view = com.letta.mobile.data.voice.alba.handsfree.HandsFreeState(notice = notice),
        capture = null,
        claim = Claim.NONE,
        selecting = null,
        pending = null,
        takeoverNext = false,
        followElapsedMs = 0,
        wakeSuppressed = false,
        live = LiveState(),
    )

    private fun talkLive(model: HandsFreeModel): HandsFreeStep = when (model.mode) {
        HandsFreeMode.OFF -> HandsFreeStep(
            model.withView { copy(mode = HandsFreeMode.ARMING) }.copy(pending = PendingStart.Talk),
            listOf(HandsFreeEffect.OpenAudio(needWake = false)),
        )
        HandsFreeMode.CONNECTING, HandsFreeMode.LIVE, HandsFreeMode.ARMING -> HandsFreeStep(model)
        else -> HandsFreeStep(
            model.copy(selecting = SelectWhy.TALK_LIVE),
            listOf(HandsFreeEffect.AbortDirect, HandsFreeEffect.StopTts, HandsFreeEffect.Select(SelectWhy.TALK_LIVE)),
        )
    }

    private fun endNow(model: HandsFreeModel): HandsFreeStep = when (model.mode) {
        HandsFreeMode.LIVE, HandsFreeMode.CONNECTING -> rearm(model, listOf(HandsFreeEffect.EndCall(EndCallWhy.USER_END)))
        HandsFreeMode.DIRECT, HandsFreeMode.TRIAGING, HandsFreeMode.CAPTURING, HandsFreeMode.FOLLOWUP ->
            rearm(model, listOf(HandsFreeEffect.AbortDirect, HandsFreeEffect.StopTts, HandsFreeEffect.DiscardCapture))
        else -> HandsFreeStep(model)
    }

    private fun audioReady(model: HandsFreeModel): HandsFreeStep {
        if (model.mode != HandsFreeMode.ARMING) return HandsFreeStep(model)
        val pending = model.pending
        val cleared = model.copy(pending = null)
        return when {
            pending is PendingStart.Tap -> TurnRules.startTap(cleared, pending.takeover)
            pending == PendingStart.Talk -> HandsFreeStep(
                cleared.copy(selecting = SelectWhy.TALK_LIVE),
                listOf(HandsFreeEffect.Select(SelectWhy.TALK_LIVE)),
            )
            else -> HandsFreeStep(cleared.copy(selecting = SelectWhy.ARM), listOf(HandsFreeEffect.Select(SelectWhy.ARM)))
        }
    }

    private fun audioFailed(model: HandsFreeModel): HandsFreeStep = HandsFreeStep(
        stopped(model, HandsFreeNotice.ARM_FAILED),
        listOf(HandsFreeEffect.CloseAudio),
    )

    private fun selectDone(model: HandsFreeModel, input: HandsFreeInput.SelectDone): HandsFreeStep {
        val why = model.selecting ?: return HandsFreeStep(model)
        if (!input.reachable) return fallback(model, AlbaFallbackReason.SIDECAR_UNREACHABLE)
        val cleared = model.copy(selecting = null)
        val epoch = input.epoch
        return when (why) {
            SelectWhy.ARM -> armSelected(cleared, epoch)
            SelectWhy.TAP -> TurnRules.claimResult(cleared, epoch, FOCUS_NONE)
            SelectWhy.TALK_LIVE -> talkSelected(cleared, epoch)
        }
    }

    private fun armSelected(model: HandsFreeModel, epoch: LeaseEpoch?): HandsFreeStep {
        val held = if (epoch != null) holding(model, epoch) else model.withView { copy(notice = HandsFreeNotice.SELECT_FAILED) }
        if (model.mode != HandsFreeMode.ARMING) return HandsFreeStep(held)
        return rearm(held, emptyList())
    }

    private fun talkSelected(model: HandsFreeModel, epoch: LeaseEpoch?): HandsFreeStep {
        if (epoch == null) {
            val failed = model.withView { copy(notice = HandsFreeNotice.SELECT_FAILED) }
            return if (model.mode == HandsFreeMode.ARMING) rearm(failed, emptyList()) else HandsFreeStep(failed)
        }
        val held = holding(model, epoch).withView { copy(mode = HandsFreeMode.CONNECTING, notice = null) }
        return HandsFreeStep(held, listOf(HandsFreeEffect.Chime(ChimeTone.UP), HandsFreeEffect.StartCall(null, null, null)))
    }

    /** [model] now holding the lease under [epoch]. */
    fun holding(model: HandsFreeModel, epoch: LeaseEpoch): HandsFreeModel =
        model.withView { copy(epoch = epoch, focus = LeaseFocus.YOU) }

    /** The device lost the lease: everything bound to its epoch stops and the engine goes back to armed (or standby). */
    fun leaseLost(model: HandsFreeModel, reason: LeaseLossReason): HandsFreeStep {
        if (reason == LeaseLossReason.RELEASED || model.view.epoch == null) return HandsFreeStep(model)
        val taken = reason == LeaseLossReason.TAKEN_OVER || reason == LeaseLossReason.FENCED
        val dropped = model.withView {
            copy(
                epoch = null,
                focus = if (taken) LeaseFocus.OTHER else LeaseFocus.NONE,
                notice = if (taken) HandsFreeNotice.TAKEN_OVER else HandsFreeNotice.LEASE_EXPIRED,
            )
        }
        if (model.mode == HandsFreeMode.OFF || model.mode == HandsFreeMode.ARMING) return HandsFreeStep(dropped)
        val ending = if (model.mode == HandsFreeMode.LIVE || model.mode == HandsFreeMode.CONNECTING) {
            listOf(HandsFreeEffect.EndCall(EndCallWhy.LEASE_LOST))
        } else {
            emptyList()
        }
        return rearm(dropped, listOf(HandsFreeEffect.AbortDirect, HandsFreeEffect.StopTts, HandsFreeEffect.DiscardCapture) + ending)
    }

    /**
     * Back to listening once nothing is playing: [first] effects, then wait for quiet. With hands-free
     * off the lease is given back and the microphone released instead (a manual use is over).
     */
    fun rearm(model: HandsFreeModel, first: List<HandsFreeEffect>): HandsFreeStep {
        val idle = model.copy(capture = null, claim = Claim.NONE, selecting = null, pending = null, followElapsedMs = 0, live = LiveState())
            .withView { copy(mode = HandsFreeMode.ENDING, idleLeftS = null, closing = false) }
        val release = !model.view.handsFree && model.view.epoch != null
        val given = if (release) idle.withView { copy(epoch = null, focus = LeaseFocus.NONE) } else idle
        val effects = first + listOfNotNull(HandsFreeEffect.ReleaseLease.takeIf { release }) + HandsFreeEffect.AwaitQuiet
        return HandsFreeStep(given, effects)
    }

    private fun quiet(model: HandsFreeModel): HandsFreeStep {
        if (model.mode != HandsFreeMode.ENDING) return HandsFreeStep(model)
        if (!model.view.handsFree) {
            return HandsFreeStep(stopped(model, model.view.notice), listOf(HandsFreeEffect.CloseAudio, HandsFreeEffect.ResetWake))
        }
        val standby = if (model.view.epoch == null) standbyNotice(model) else model.view.notice
        return HandsFreeStep(
            model.copy(wakeSuppressed = false).withView { copy(mode = HandsFreeMode.ARMED, notice = standby) },
            listOf(HandsFreeEffect.ResetWake),
        )
    }

    private fun standbyNotice(model: HandsFreeModel): HandsFreeNotice =
        if (model.view.focus == LeaseFocus.OTHER) HandsFreeNotice.STANDBY else HandsFreeNotice.NO_ACTIVE_DEVICE

    /** Alba is over: tear everything down and tell the app to take the conversation back with the cascade. */
    fun fallback(model: HandsFreeModel, reason: AlbaFallbackReason): HandsFreeStep {
        val effects = buildList {
            add(HandsFreeEffect.AbortDirect)
            add(HandsFreeEffect.StopTts)
            if (model.mode == HandsFreeMode.LIVE || model.mode == HandsFreeMode.CONNECTING) add(HandsFreeEffect.EndCall(EndCallWhy.USER_END))
            if (model.view.epoch != null) add(HandsFreeEffect.ReleaseLease)
            add(HandsFreeEffect.CloseAudio)
            add(HandsFreeEffect.ResetWake)
            add(HandsFreeEffect.Chime(ChimeTone.DOWN))
            add(HandsFreeEffect.Fallback(reason))
        }
        return HandsFreeStep(stopped(model), effects)
    }

    /** A wake or tap's capture begins: effects for a fresh capture of [origin]. */
    fun beginCapture(model: HandsFreeModel, origin: CaptureOrigin, preroll: Int, claim: Claim, first: List<HandsFreeEffect>): HandsFreeStep {
        val rid = TriageRid("${model.ridPrefix}-${model.ridCount + 1}")
        val next = model.copy(
            capture = CaptureState(rid, origin, audioMs = preroll),
            claim = claim,
            ridCount = model.ridCount + 1,
        ).withView { copy(mode = HandsFreeMode.CAPTURING, notice = null) }
        return HandsFreeStep(next, first + HandsFreeEffect.StartCapture(rid, origin, preroll))
    }

    private val FOCUS_NONE = LeaseFocus.NONE
}
