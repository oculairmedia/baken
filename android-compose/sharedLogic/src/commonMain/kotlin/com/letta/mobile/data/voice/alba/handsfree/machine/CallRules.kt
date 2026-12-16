package com.letta.mobile.data.voice.alba.handsfree.machine

import com.letta.mobile.data.voice.alba.handsfree.HandsFreeMode
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeNotice
import com.letta.mobile.data.voice.alba.handsfree.effect.EndCallWhy
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.input.DirectOutcome
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.lease.LeaseLossReason
import com.letta.mobile.data.voice.alba.live.CallEndCause
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AutoEndKind
import kotlin.math.ceil

/** The direct answer, the live call, the idle end and the auto end of a finished conversation. */
internal object CallRules {
    private const val USER_LOUDER = 1.5f
    private const val USER_RUN_MS = 150
    private const val CANDIDATE_STALE_MS = 300
    private const val UTT_END_SILENCE_MS = 700
    private const val UTT_MAX_MS = 12_000
    private const val UTT_MIN_SPEECH_MS = 250
    private const val CLASSIFY_KEPT_MS = 300
    private const val CANDIDATE_TTL_MS = 30_000
    private const val GOODBYE_WAIT_MS = 1_200
    private const val GRACE_MS = 1_750
    private const val CLOSING_RELAX = 0.15
    private const val IDLE_SHOWN_FROM_S = 5
    private const val MS_PER_SECOND = 1000
    private const val SINCE_KEEP = 600
    private const val TAIL_KEEP = 300
    private val GOODBYE = Regex(
        """\b(bye|goodbye|good ?night|take care|talk (to you )?(soon|later)|see you|have a (good|great|nice|lovely)|anytime|enjoy)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ASKED = Regex("""\?["')\]]*$""")

    fun on(model: HandsFreeModel, input: HandsFreeInput): HandsFreeStep = when (input) {
        HandsFreeInput.CallConnected -> connected(model)
        HandsFreeInput.MicGateOpened -> HandsFreeStep(model.copy(live = model.live.copy(micOpen = true)))
        is HandsFreeInput.CallEnded -> callEnded(model, input)
        is HandsFreeInput.DirectDone -> directDone(model, input.outcome)
        is HandsFreeInput.AlbaSaid -> HandsFreeStep(said(model, input.text))
        is HandsFreeInput.HelperPending -> HandsFreeStep(model.copy(live = model.live.copy(helpersPending = input.count)))
        is HandsFreeInput.UtteranceClassified -> HandsFreeStep(classified(model, input))
        HandsFreeInput.KeepTalking -> cancelClose(model, "tap")
        else -> HandsFreeStep(model)
    }

    // ---- direct answer

    private fun directDone(model: HandsFreeModel, outcome: DirectOutcome): HandsFreeStep {
        if (model.mode != HandsFreeMode.DIRECT) return HandsFreeStep(model)
        if (outcome == DirectOutcome.LEASE_LOST) return LifecycleRules.leaseLost(model, LeaseLossReason.FENCED)
        val noted = if (outcome == DirectOutcome.FAILED) model.withView { copy(notice = HandsFreeNotice.DIRECT_FAILED) } else model
        if (noted.settings.followUpS <= 0) return LifecycleRules.rearm(noted, emptyList())
        return HandsFreeStep(noted.copy(followElapsedMs = 0).withView { copy(mode = HandsFreeMode.FOLLOWUP) })
    }

    // ---- call lifecycle

    private fun connected(model: HandsFreeModel): HandsFreeStep {
        if (model.mode != HandsFreeMode.CONNECTING) return HandsFreeStep(model)
        return HandsFreeStep(model.copy(live = LiveState()).withView { copy(mode = HandsFreeMode.LIVE, notice = null) })
    }

    private fun callEnded(model: HandsFreeModel, input: HandsFreeInput.CallEnded): HandsFreeStep {
        if (model.mode != HandsFreeMode.LIVE && model.mode != HandsFreeMode.CONNECTING) return HandsFreeStep(model)
        val cause = input.end.cause
        return when {
            cause == CallEndCause.FENCED && model.mode == HandsFreeMode.LIVE -> LifecycleRules.leaseLost(model, LeaseLossReason.FENCED)
            cause == CallEndCause.LOCAL_END -> HandsFreeStep(model)
            input.end.fallback != null -> LifecycleRules.fallback(model, checkNotNull(input.end.fallback))
            else -> LifecycleRules.rearm(model, emptyList())
        }
    }

    private fun said(model: HandsFreeModel, text: AlbaText): HandsFreeModel {
        val live = model.live
        return model.copy(live = live.copy(albaSince = (live.albaSince + text.value).takeLast(SINCE_KEEP), albaTail = (live.albaTail + text.value).takeLast(TAIL_KEEP)))
    }

    // ---- frames of a live call

    fun liveFrame(model: HandsFreeModel, input: HandsFreeInput.Mic): HandsFreeStep {
        val now = model.live.clockMs + input.ms
        val ticked = model.copy(live = model.live.copy(clockMs = now))
        val auto = if (ticked.settings.autoEnd && ticked.live.micOpen) autoEnd(ticked, input, now) else HandsFreeStep(ticked)
        if (auto.model.mode != HandsFreeMode.LIVE) return auto
        return idle(auto, input, now)
    }

    private fun idle(step: HandsFreeStep, input: HandsFreeInput.Mic, now: Long): HandsFreeStep {
        val model = step.model
        val active = input.level > model.speechThreshold * USER_LOUDER || input.albaTalking || model.live.helpersPending > 0
        val last = if (active) now else model.live.lastActivityMs
        val leftS = model.settings.idleEndS - (now - last).toDouble() / MS_PER_SECOND
        val shown = if (leftS <= IDLE_SHOWN_FROM_S) maxOf(0.0, ceil(leftS)).toInt() else null
        val updated = model.copy(live = model.live.copy(lastActivityMs = last)).withView { copy(idleLeftS = shown) }
        if (leftS > 0) return HandsFreeStep(updated, step.effects)
        return LifecycleRules.rearm(updated, listOf(HandsFreeEffect.EndCall(EndCallWhy.IDLE))).let { HandsFreeStep(it.model, step.effects + it.effects) }
    }

    // ---- auto end

    private fun autoEnd(model: HandsFreeModel, input: HandsFreeInput.Mic, now: Long): HandsFreeStep {
        val speaking = input.level > model.speechThreshold * USER_LOUDER
        var live = model.live
        live = if (speaking) live.copy(userRunMs = live.userRunMs + input.ms, lastUserSpeechMs = now) else live.copy(userRunMs = 0)
        var step = HandsFreeStep(model.copy(live = live))
        if (live.userRunMs >= USER_RUN_MS) step = userSpoke(step, now)
        step = segment(step, input, speaking, now)
        return decide(step, input, now)
    }

    private fun userSpoke(step: HandsFreeStep, now: Long): HandsFreeStep {
        val closing = step.model.live.closing
        val cancelled = if (closing != null) cancelClose(step.model, "user_spoke") else step
        val live = cancelled.model.live
        val stale = live.candidate?.let { now - it.uttEndMs > CANDIDATE_STALE_MS } == true
        val kept = if (stale) cancelled.model.copy(live = live.copy(candidate = null)) else cancelled.model
        return HandsFreeStep(kept, step.effects + cancelled.effects)
    }

    /** Cuts the user's speech into utterances and asks the classifier about each finished one. */
    private fun segment(step: HandsFreeStep, input: HandsFreeInput.Mic, speaking: Boolean, now: Long): HandsFreeStep {
        var live = step.model.live
        if (speaking) {
            if (!live.uttActive) live = live.copy(uttActive = true, uttSpeechMs = 0, uttAudioMs = 0)
            live = live.copy(uttSilenceMs = 0, uttSpeechMs = live.uttSpeechMs + input.ms)
        } else if (live.uttActive) {
            live = live.copy(uttSilenceMs = live.uttSilenceMs + input.ms)
        }
        if (!live.uttActive) return HandsFreeStep(step.model.copy(live = live), step.effects)
        live = live.copy(uttAudioMs = live.uttAudioMs + input.ms)
        if (live.uttSilenceMs < UTT_END_SILENCE_MS && live.uttAudioMs < UTT_MAX_MS) return HandsFreeStep(step.model.copy(live = live), step.effects)
        val keep = live.uttSpeechMs >= UTT_MIN_SPEECH_MS
        val ended = live.copy(uttActive = false)
        if (!keep) return HandsFreeStep(step.model.copy(live = ended), step.effects)
        val seq = ended.uttSeq + 1
        val uttEnd = now - ended.uttSilenceMs
        val classify = ended.copy(uttSeq = seq, classifying = seq to uttEnd, albaSince = "")
        val effect = HandsFreeEffect.ClassifyUtterance(seq, ended.uttAudioMs, AlbaText(ended.albaTail))
        return HandsFreeStep(step.model.copy(live = classify), step.effects + effect)
    }

    private fun classified(model: HandsFreeModel, input: HandsFreeInput.UtteranceClassified): HandsFreeModel {
        val live = model.live
        val pending = live.classifying ?: return model
        if (pending.first != input.seq || input.seq != live.uttSeq) return model
        val cleared = live.copy(classifying = null)
        if (live.lastUserSpeechMs > pending.second + CLASSIFY_KEPT_MS) return model.copy(live = cleared)
        return model.copy(live = cleared.copy(candidate = CloseCandidate(input.ending, input.question, pending.second)))
    }

    private fun decide(step: HandsFreeStep, input: HandsFreeInput.Mic, now: Long): HandsFreeStep {
        val model = step.model
        val live = model.live
        val closing = live.closing
        if (closing != null) return graceWindow(step, closing, input, now)
        val candidate = live.candidate ?: return step
        if (now - candidate.uttEndMs > CANDIDATE_TTL_MS) return HandsFreeStep(model.copy(live = live.copy(candidate = null)), step.effects)
        val reply = live.albaSince.trim()
        val goodbye = GOODBYE.containsMatchIn(reply)
        val threshold = model.settings.autoEndThreshold
        val confident = candidate.ending >= threshold || (goodbye && candidate.ending >= threshold - CLOSING_RELAX)
        val blocked = !confident || candidate.question || ASKED.containsMatchIn(reply) || input.albaAudible || live.helpersPending > 0
        if (blocked || now - candidate.uttEndMs < GOODBYE_WAIT_MS) return step
        val begun = model.copy(live = live.copy(closing = Closing(now, now, candidate.uttEndMs)))
            .withView { copy(closing = true, notice = HandsFreeNotice.ENDING_SOON) }
        return HandsFreeStep(begun, step.effects)
    }

    private fun graceWindow(step: HandsFreeStep, closing: Closing, input: HandsFreeInput.Mic, now: Long): HandsFreeStep {
        val model = step.model
        return when {
            model.live.helpersPending > 0 -> cancelClose(model, "pending_work").let { HandsFreeStep(it.model, step.effects + it.effects) }
            input.albaAudible -> HandsFreeStep(model.copy(live = model.live.copy(closing = closing.copy(sinceMs = now))), step.effects)
            now - closing.sinceMs >= GRACE_MS -> finishClose(model, closing, now).let { HandsFreeStep(it.model, step.effects + it.effects) }
            else -> step
        }
    }

    /** The grace window was interrupted (speech, a tap, work arriving): the call goes on. */
    private fun cancelClose(model: HandsFreeModel, reason: String): HandsFreeStep {
        val closing = model.live.closing ?: return HandsFreeStep(model)
        val held = model.live.clockMs - closing.startedMs
        val cleared = model.copy(live = model.live.copy(closing = null, candidate = null)).withView { copy(closing = false, notice = null) }
        return HandsFreeStep(cleared, listOf(HandsFreeEffect.ReportAutoEnd(AutoEndKind.CANCELLED, reason, held)))
    }

    private fun finishClose(model: HandsFreeModel, closing: Closing, now: Long): HandsFreeStep {
        val report = HandsFreeEffect.ReportAutoEnd(AutoEndKind.ENDED, "conversation_over", now - closing.uttEndMs)
        return LifecycleRules.rearm(model, listOf(report, HandsFreeEffect.EndCall(EndCallWhy.CONVERSATION_OVER)))
    }

}
