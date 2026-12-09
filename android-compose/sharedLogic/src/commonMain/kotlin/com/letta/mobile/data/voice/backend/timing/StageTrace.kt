package com.letta.mobile.data.voice.backend.timing

import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventShapes
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.EventSender
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus

/**
 * The stages of one user turn on the plugin clock (null: the stage did not happen). See the contract's "Stage clock" section
 * for the exact definition of each.
 */
internal class UserTurnStages {
    /** `user.speech_started`: the plugin decided the user began speaking. */
    var speechStart: StageMs? = null

    /** `user.speech_ended`: the plugin decided the user finished (the endpoint decision). */
    var speechEnd: StageMs? = null

    /** The first `user.transcript.partial` of the turn; null when the recogniser is final-only. */
    var firstPartial: StageMs? = null

    /** `user.transcript.final`. */
    var finalTranscript: StageMs? = null
}

/** The stages of one reply item; [inReplyTo] names the user item it answers, when known. */
internal class ReplyStages(val itemId: LiveItemId, val inReplyTo: LiveItemId?) {
    /** `reply.started`: the first token or the decision to answer. */
    var replyStarted: StageMs? = null

    /** The first `reply.audio` chunk. */
    var firstAudioOut: StageMs? = null

    /** The last `reply.audio` chunk emitted. */
    var lastAudioOut: StageMs? = null

    /** `barge_in`: the plugin has the interruption signal (its own detection, or receipt of the host's `reply.cancel`). */
    var bargeInReceived: StageMs? = null

    /** `reply.done.audio_stopped_ms`: after this instant no more audio of the item leaves the plugin. */
    var audioStopped: StageMs? = null

    /** `reply.done`. */
    var done: StageMs? = null

    /** How the reply ended. */
    var status: ResponseStatus? = null
}

/**
 * The stage timestamps of a call, derived from its plugin events, with every ordering invariant the contract states checked
 * into [violations]. Latencies are signed differences of two stages on the one plugin clock, so any two backends compare on
 * the same definitions.
 */
internal class StageTrace private constructor(
    val users: Map<LiveItemId, UserTurnStages>,
    val replies: Map<LiveItemId, ReplyStages>,
    val end: StageMs?,
    val violations: List<StageViolation>,
) {
    /** Utterance length as the plugin saw it: `speech_end - speech_start`. */
    fun utteranceMs(user: LiveItemId): Long? = span(users[user]?.speechStart, users[user]?.speechEnd)

    /** `first_partial - speech_start`. */
    fun firstPartialMs(user: LiveItemId): Long? = span(users[user]?.speechStart, users[user]?.firstPartial)

    /** `final_transcript - speech_end`. */
    fun transcriptMs(user: LiveItemId): Long? = span(users[user]?.speechEnd, users[user]?.finalTranscript)

    /** `reply_started - speech_end` for the reply that answers [user]; negative when the model began before the user finished. */
    fun decisionMs(user: LiveItemId): Long? = reply(user)?.let { span(users[user]?.speechEnd, it.replyStarted) }

    /** `first_audio_out - speech_end` for the reply that answers [user]: the response latency. */
    fun responseMs(user: LiveItemId): Long? = reply(user)?.let { span(users[user]?.speechEnd, it.firstAudioOut) }

    /** `audio_stopped_after_barge_in - barge_in_received` for reply item [item]: the interruption stop time. */
    fun stopMs(item: LiveItemId): Long? = span(replies[item]?.bargeInReceived, replies[item]?.audioStopped)

    private fun reply(user: LiveItemId): ReplyStages? = replies.values.firstOrNull { it.inReplyTo == user }

    private fun span(from: StageMs?, to: StageMs?): Long? = if (from == null || to == null) null else to.since(from)

    companion object {
        /** The trace of [events] (both directions may be mixed; only plugin events carry stamps). */
        fun of(events: List<BackendEvent>): StageTrace = Builder().apply { events.forEach(::observe) }.finish()
    }

    private class Builder {
        val userEvents = setOf(
            BackendEventType.USER_SPEECH_STARTED, BackendEventType.USER_SPEECH_ENDED,
            BackendEventType.USER_TRANSCRIPT_PARTIAL, BackendEventType.USER_TRANSCRIPT_FINAL,
        )
        val users = linkedMapOf<LiveItemId, UserTurnStages>()
        val replies = linkedMapOf<LiveItemId, ReplyStages>()
        val problems = mutableListOf<StageViolation>()
        var end: StageMs? = null
        var opened = false
        var clock = StageMs(0)

        fun observe(event: BackendEvent) {
            if (event.type == BackendEventType.SESSION_OPEN) opened = true
            if (BackendEventShapes.byType[event.type]?.sender != EventSender.PLUGIN) return
            stampOf(event)?.let { record(event, it) }
        }

        private fun stampOptional(event: BackendEvent): Boolean {
            val preOpenEnding = event.type in BackendEventShapes.clockOptional && !opened
            return event.type == BackendEventType.HELLO_ACK || preOpenEnding
        }

        private fun stampOf(event: BackendEvent): StageMs? {
            val raw = event.tMs
            if (raw == null) {
                if (!stampOptional(event)) problems += StageViolation(ViolationKind.MISSING_STAMP, event = event.type)
                return null
            }
            val t = StageMs(raw)
            if (raw < 0) problems += StageViolation(ViolationKind.NEGATIVE_STAMP, event = event.type)
            if (t < clock) problems += StageViolation(ViolationKind.CLOCK_WENT_BACK, event = event.type)
            clock = maxOf(clock, t)
            return t
        }

        private fun record(event: BackendEvent, t: StageMs) {
            when {
                event.type == BackendEventType.ENDED -> end = t
                event.type in userEvents -> recordUser(event, t)
                else -> recordReply(event, t)
            }
        }

        private fun recordUser(event: BackendEvent, t: StageMs) {
            val user = users.getOrPut(LiveItemId(event.itemId.orEmpty())) { UserTurnStages() }
            when (event.type) {
                BackendEventType.USER_SPEECH_STARTED -> user.speechStart = t
                BackendEventType.USER_SPEECH_ENDED -> user.speechEnd = t
                BackendEventType.USER_TRANSCRIPT_PARTIAL -> partial(event, user, t)
                else -> user.finalTranscript = t
            }
        }

        private fun partial(event: BackendEvent, user: UserTurnStages, t: StageMs) {
            if (user.finalTranscript != null) {
                problems += StageViolation(ViolationKind.PARTIAL_AFTER_FINAL, event.itemId?.let(::LiveItemId), event = event.type)
            }
            user.firstPartial = user.firstPartial ?: t
        }

        private fun replyOf(event: BackendEvent): ReplyStages? {
            val item = LiveItemId(event.itemId ?: event.replyItemId ?: return null)
            return replies.getOrPut(item) { ReplyStages(item, event.inReplyTo?.let(::LiveItemId)) }
        }

        private fun recordReply(event: BackendEvent, t: StageMs) {
            val reply = replyOf(event) ?: return
            when (event.type) {
                BackendEventType.REPLY_STARTED -> reply.replyStarted = t
                BackendEventType.REPLY_AUDIO -> audio(reply, t)
                BackendEventType.BARGE_IN -> bargeIn(reply, t)
                BackendEventType.REPLY_DONE -> done(reply, event, t)
                else -> Unit
            }
        }

        private fun bargeIn(reply: ReplyStages, t: StageMs) {
            reply.bargeInReceived = reply.bargeInReceived ?: t
        }

        private fun audio(reply: ReplyStages, t: StageMs) {
            reply.firstAudioOut = reply.firstAudioOut ?: t
            reply.lastAudioOut = t
        }

        private fun done(reply: ReplyStages, event: BackendEvent, t: StageMs) {
            reply.done = t
            reply.audioStopped = event.audioStoppedMs?.let(::StageMs)
            reply.status = event.status
        }

        fun finish(): StageTrace {
            val ordering = StageOrdering(users, problems)
            users.forEach { (item, stages) -> ordering.checkUser(item, stages) }
            replies.values.forEach(ordering::checkReply)
            end?.let { if (it < clock) problems += StageViolation(ViolationKind.ENDED_BEFORE_LAST_STAMP) }
            return StageTrace(users, replies, end, problems)
        }
    }
}

/** The ordering invariants of the contract's "Stage clock" section, appended to [problems] as they are found broken. */
private class StageOrdering(
    private val users: Map<LiveItemId, UserTurnStages>,
    private val problems: MutableList<StageViolation>,
) {
    fun checkUser(item: LiveItemId, u: UserTurnStages) {
        val start = u.speechStart.at(Stage.SPEECH_START)
        val partial = u.firstPartial.at(Stage.FIRST_PARTIAL)
        val end = u.speechEnd.at(Stage.SPEECH_END)
        val final = u.finalTranscript.at(Stage.FINAL_TRANSCRIPT)
        before(item, start, end)
        before(item, start, partial)
        before(item, partial, final)
        before(item, end, final)
        if (u.speechStart == null && u.finalTranscript != null) {
            problems += StageViolation(ViolationKind.TRANSCRIPT_WITHOUT_SPEECH_START, item)
        }
    }

    fun checkReply(r: ReplyStages) {
        val item = r.itemId
        val started = r.replyStarted.at(Stage.REPLY_STARTED)
        val barge = r.bargeInReceived.at(Stage.BARGE_IN_RECEIVED)
        val stopped = r.audioStopped.at(Stage.AUDIO_STOPPED)
        val done = r.done.at(Stage.REPLY_DONE)
        val answered = r.inReplyTo?.let(users::get)?.speechStart.at(Stage.SPEECH_START)
        before(item, started, r.firstAudioOut.at(Stage.FIRST_AUDIO_OUT))
        before(item, r.firstAudioOut.at(Stage.FIRST_AUDIO_OUT), done)
        before(item, answered, started)
        before(item, started, barge)
        before(item, barge, stopped)
        before(item, r.lastAudioOut.at(Stage.LAST_AUDIO_OUT), stopped)
        before(item, stopped, done)
        if (interruptedWithoutStop(r)) problems += StageViolation(ViolationKind.INTERRUPTED_WITHOUT_AUDIO_STOPPED, item)
    }

    private fun interruptedWithoutStop(r: ReplyStages): Boolean {
        val stopped = r.status == ResponseStatus.INCOMPLETE || r.status == ResponseStatus.CANCELLED
        val interrupted = r.bargeInReceived != null
        val unreported = r.audioStopped == null
        return interrupted && stopped && unreported
    }

    private fun StageMs?.at(stage: Stage): StageMark = StageMark(stage, this)

    private fun before(item: LiveItemId, earlier: StageMark, later: StageMark) {
        val from = earlier.at ?: return
        val to = later.at ?: return
        if (from > to) problems += StageViolation(ViolationKind.OUT_OF_ORDER, item, earlier.stage, later.stage)
    }
}
