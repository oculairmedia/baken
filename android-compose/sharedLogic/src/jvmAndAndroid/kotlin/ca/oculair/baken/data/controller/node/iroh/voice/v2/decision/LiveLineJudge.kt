package ca.oculair.baken.data.controller.node.iroh.voice.v2.decision

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** How one judgement of a live line ended; `wire` is its telemetry value. */
internal enum class LiveLineOutcome(val wire: String) {
    /** The line needs a lookup or the agent: the host may delegate it. */
    UPDATE("update"),
    CANCEL("cancel"),
    DELEGATE("delegate"),

    /** The model answered and the line needs neither. */
    PASS("pass"),

    /** The model could not answer (no credential, refused, down, a wrong-shaped answer). */
    UNAVAILABLE("unavailable"),

    /** The model did not answer within [LiveLineJudge.JUDGE_TIMEOUT_MS]. */
    TIMEOUT("timeout"),

    /** The peer may not read the conversation (before or after asking): nothing was sent, or the answer is dropped. */
    NOT_PERMITTED("not_permitted"),
}

/** What the decision model said about one line, with the two scores when it answered. Carries no words. */
internal class LiveLineVerdict(val outcome: LiveLineOutcome, val lookup: Double? = null, val agent: Double? = null) {
    val delegates: Boolean get() = outcome == LiveLineOutcome.DELEGATE
}

/**
 * Asks the host's decision model (TypeSafe Jev) whether one final user line of a live call needs current outside facts
 * ([HostVoiceQuestions.NEEDS_LOOKUP]) or the user's own agent ([HostVoiceQuestions.NEEDS_AGENT]). The question text is the host's
 * compiled constants, the state is the user's own words and the call's last few turns, and only while the peer may read the
 * conversation ([mayRead], the live-context read check), asked before and after. Bounded by [JUDGE_TIMEOUT_MS]; a model that
 * cannot answer in time is no verdict, never an exception. One `live.jevGate` telemetry event per judgement: outcome, latency and
 * scores, no words.
 */
internal class LiveLineJudge(
    private val model: VoiceDecisionModel,
    private val agent: VoiceAgentId,
    private val call: String,
    private val mayRead: () -> Boolean,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    /** The verdict on [line], said after [context] (the call's preceding turns, or null). */
    suspend fun judge(line: String, context: String?, running: Boolean = false): LiveLineVerdict {
        val started = clock.markNow()
        val verdict = ask(line, context, running)
        Telemetry.event(
            TAG, EVENT, "callId" attr call, "outcome" attr verdict.outcome.wire,
            "latencyMs" attr started.elapsedNow().inWholeMilliseconds,
            "needsLookup" attr verdict.lookup, "needsAgent" attr verdict.agent,
        )
        return verdict
    }

    private suspend fun ask(line: String, context: String?, running: Boolean = false): LiveLineVerdict {
        if (!mayRead()) return LiveLineVerdict(LiveLineOutcome.NOT_PERMITTED)
        val request = VoiceJudgementRequest(
            VoiceText(line), context = context?.let(::VoiceText), agentId = agent, questions = if (running) UPDATES else QUESTIONS,
        )
        val judgement = try {
            withTimeoutOrNull(JUDGE_TIMEOUT_MS) { model.judge(request) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            VoiceJudgement.Unavailable
        }
        return when {
            judgement == null -> LiveLineVerdict(LiveLineOutcome.TIMEOUT)
            !mayRead() -> LiveLineVerdict(LiveLineOutcome.NOT_PERMITTED)
            running -> updateVerdict(judgement)
            else -> verdictOf(judgement)
        }
    }

    private fun updateVerdict(judgement: VoiceJudgement): LiveLineVerdict {
        val scores = (judgement as? VoiceJudgement.Answered)?.scores
        val outcome = when {
            scores == null -> LiveLineOutcome.UNAVAILABLE
            (scores[CANCEL.id]?.value ?: 0.0) >= DELEGATE_MIN -> LiveLineOutcome.CANCEL
            (scores[UPDATE.id]?.value ?: 0.0) >= DELEGATE_MIN -> LiveLineOutcome.UPDATE
            else -> LiveLineOutcome.PASS
        }
        return LiveLineVerdict(outcome)
    }

    private fun verdictOf(judgement: VoiceJudgement): LiveLineVerdict {
        val scores = (judgement as? VoiceJudgement.Answered)?.scores
        val lookup = scores?.get(HostVoiceQuestions.NEEDS_LOOKUP.id)?.value
        val agent = scores?.get(HostVoiceQuestions.NEEDS_AGENT.id)?.value
        if (lookup == null || agent == null) return LiveLineVerdict(LiveLineOutcome.UNAVAILABLE)
        val outcome = if (maxOf(lookup, agent) >= DELEGATE_MIN) LiveLineOutcome.DELEGATE else LiveLineOutcome.PASS
        return LiveLineVerdict(outcome, lookup, agent)
    }

    internal companion object {
        /**
         * At or above this probability of either question the host delegates the line itself. Higher than the hands-free triage's
         * 0.5 because a false positive here is an unsolicited agent turn and spoken answer in the middle of a conversation, and it
         * holds the call's one delegation slot (a model call meanwhile is answered busy); 0.7 is the host's existing bar for acting
         * unprompted in a live call (`TriageThresholds.closingMin`, the handoff's retain score).
         */
        const val DELEGATE_MIN = 0.7

        /** How long one judgement may take; the voice is replying meanwhile, so this bounds only the host's own delegation. */
        const val JUDGE_TIMEOUT_MS = 1_500L

        /** The telemetry event, one per judgement. */
        const val EVENT = "live.jevGate"
        const val TAG = "VoiceLive"

        private val UPDATE = HostVoiceQuestions.NEEDS_AGENT.copy(
            id = "update_task", instructions = "A task is running. Does the user correct or add to it, rather than chat or ask for status?",
            criteria = listOf("Correction or addition", "Unrelated or small talk"),
        )
        private val CANCEL = UPDATE.copy(
            id = "cancel_task", instructions = "Does the user want the running task stopped, not just corrected?",
            criteria = listOf("Stop task", "Keep task"),
        )
        private val UPDATES = listOf(UPDATE, CANCEL)
        private val QUESTIONS = listOf(HostVoiceQuestions.NEEDS_LOOKUP, HostVoiceQuestions.NEEDS_AGENT)

        /**
         * The judge for one live call, or null when the host must not delegate on its own: no decision [model], no read check
         * ([mayRead] null: the call could not prepare one), the call did not negotiate `tools`, or the plugin's [manifest] does
         * not take host-originated results (`tools.host_delegation`, contract section 7).
         */
        fun forCall(
            model: VoiceDecisionModel?,
            agent: VoiceAgentId,
            call: String,
            mayRead: (() -> Boolean)?,
            extensions: Set<String>,
            manifest: PluginManifest?,
        ): LiveLineJudge? {
            if (model == null || mayRead == null || "tools" !in extensions) return null
            if (manifest?.extensions?.tools?.hostDelegation != true) return null
            return LiveLineJudge(model, agent, call, mayRead)
        }
    }
}
