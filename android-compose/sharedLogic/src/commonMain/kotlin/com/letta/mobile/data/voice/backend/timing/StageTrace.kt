package com.letta.mobile.data.voice.backend.timing

import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventShapes
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.EventSender

/**
 * The stages of one user turn, in plugin-clock milliseconds since `session.open` (null: the stage did not happen). See the
 * contract's "Stage clock" section for the exact definition of each.
 */
internal class UserTurnStages {
    /** `user.speech_started`: the plugin decided the user began speaking. */
    var speechStart: Long? = null

    /** `user.speech_ended`: the plugin decided the user finished (the endpoint decision). */
    var speechEnd: Long? = null

    /** The first `user.transcript.partial` of the turn; null when the recogniser is final-only. */
    var firstPartial: Long? = null

    /** `user.transcript.final`. */
    var finalTranscript: Long? = null
}

/** The stages of one reply item. */
internal class ReplyStages(val itemId: String, val inReplyTo: String?) {
    /** `reply.started`: the first token or the decision to answer. */
    var replyStarted: Long? = null

    /** The first `reply.audio` chunk. */
    var firstAudioOut: Long? = null

    /** The last `reply.audio` chunk emitted. */
    var lastAudioOut: Long? = null

    /** `barge_in`: the plugin has the interruption signal (its own detection, or receipt of the host's `reply.cancel`). */
    var bargeInReceived: Long? = null

    /** `reply.done.audio_stopped_ms`: after this instant no more audio of the item leaves the plugin. */
    var audioStopped: Long? = null

    /** `reply.done`. */
    var done: Long? = null

    /** How the reply ended, as the `reply.done` status wire string. */
    var status: String? = null
}

/**
 * The stage timestamps of a call, derived from its plugin events, with every ordering invariant the contract states checked
 * into [violations]. Latencies are signed differences of two stages on the one plugin clock, so any two backends compare on
 * the same definitions.
 */
internal class StageTrace private constructor(
    val users: Map<String, UserTurnStages>,
    val replies: Map<String, ReplyStages>,
    val end: Long?,
    val violations: List<String>,
) {
    /** Utterance length as the plugin saw it: `speech_end - speech_start`. */
    fun utteranceMs(user: String): Long? = diff(users[user]?.speechStart, users[user]?.speechEnd)

    /** `first_partial - speech_start`. */
    fun firstPartialMs(user: String): Long? = diff(users[user]?.speechStart, users[user]?.firstPartial)

    /** `final_transcript - speech_end`. */
    fun transcriptMs(user: String): Long? = diff(users[user]?.speechEnd, users[user]?.finalTranscript)

    /** `reply_started - speech_end` for the reply that answers [user]; negative when the model began before the user finished. */
    fun decisionMs(user: String): Long? = reply(user)?.let { diff(users[user]?.speechEnd, it.replyStarted) }

    /** `first_audio_out - speech_end` for the reply that answers [user]: the response latency. */
    fun responseMs(user: String): Long? = reply(user)?.let { diff(users[user]?.speechEnd, it.firstAudioOut) }

    /** `audio_stopped_after_barge_in - barge_in_received` for reply item [item]: the interruption stop time. */
    fun stopMs(item: String): Long? = diff(replies[item]?.bargeInReceived, replies[item]?.audioStopped)

    private fun reply(user: String): ReplyStages? = replies.values.firstOrNull { it.inReplyTo == user }

    private fun diff(from: Long?, to: Long?): Long? = if (from == null || to == null) null else to - from

    companion object {
        /** The trace of [events] (both directions may be mixed; only plugin events carry stamps). */
        fun of(events: List<BackendEvent>): StageTrace = Builder().apply { events.forEach(::observe) }.finish()
    }

    private class Builder {
        val userEvents = setOf(
            BackendEventType.USER_SPEECH_STARTED, BackendEventType.USER_SPEECH_ENDED,
            BackendEventType.USER_TRANSCRIPT_PARTIAL, BackendEventType.USER_TRANSCRIPT_FINAL,
        )
        val users = linkedMapOf<String, UserTurnStages>()
        val replies = linkedMapOf<String, ReplyStages>()
        val problems = mutableListOf<String>()
        var end: Long? = null
        var opened = false
        var clock = 0L

        fun observe(event: BackendEvent) {
            if (event.type == BackendEventType.SESSION_OPEN) opened = true
            if (BackendEventShapes.byType[event.type]?.sender != EventSender.PLUGIN) return
            stampOf(event)?.let { record(event, it) }
        }

        private fun stampOptional(event: BackendEvent): Boolean {
            val preOpenEnding = event.type in BackendEventShapes.clockOptional && !opened
            return event.type == BackendEventType.HELLO_ACK || preOpenEnding
        }

        private fun stampOf(event: BackendEvent): Long? {
            val t = event.tMs
            if (t == null) {
                if (!stampOptional(event)) problems += "${event.type.wire} has no t_ms"
                return null
            }
            if (t < 0) problems += "${event.type.wire} t_ms is negative"
            if (t < clock) problems += "${event.type.wire} t_ms $t goes back from $clock"
            clock = maxOf(clock, t)
            return t
        }

        private fun record(event: BackendEvent, t: Long) {
            when {
                event.type == BackendEventType.ENDED -> end = t
                event.type in userEvents -> recordUser(event, t)
                else -> recordReply(event, t)
            }
        }

        private fun recordUser(event: BackendEvent, t: Long) {
            val user = user(event)
            when (event.type) {
                BackendEventType.USER_SPEECH_STARTED -> user.speechStart = t
                BackendEventType.USER_SPEECH_ENDED -> user.speechEnd = t
                BackendEventType.USER_TRANSCRIPT_PARTIAL -> user.firstPartial = user.firstPartial ?: t
                else -> user.finalTranscript = t
            }
        }

        private fun user(event: BackendEvent): UserTurnStages = users.getOrPut(event.itemId.orEmpty()) { UserTurnStages() }

        private fun recordReply(event: BackendEvent, t: Long) {
            val item = event.itemId ?: event.replyItemId ?: return
            val reply = replies.getOrPut(item) { ReplyStages(item, event.inReplyTo) }
            when (event.type) {
                BackendEventType.REPLY_STARTED -> reply.replyStarted = t
                BackendEventType.REPLY_AUDIO -> audio(reply, t)
                BackendEventType.BARGE_IN -> bargeIn(reply, t)
                BackendEventType.REPLY_DONE -> done(reply, event, t)
                else -> Unit
            }
        }

        private fun bargeIn(reply: ReplyStages, t: Long) {
            reply.bargeInReceived = reply.bargeInReceived ?: t
        }

        private fun audio(reply: ReplyStages, t: Long) {
            reply.firstAudioOut = reply.firstAudioOut ?: t
            reply.lastAudioOut = t
        }

        private fun done(reply: ReplyStages, event: BackendEvent, t: Long) {
            reply.done = t
            reply.audioStopped = event.audioStoppedMs
            reply.status = event.status?.name
        }

        fun finish(): StageTrace {
            val ordering = StageOrdering(users, problems)
            users.forEach { (item, stages) -> ordering.checkUser(item, stages) }
            replies.values.forEach(ordering::checkReply)
            end?.let { if (it < clock) problems += "ended t_ms $it is before the last stamp $clock" }
            return StageTrace(users, replies, end, problems)
        }
    }
}

/** The ordering invariants of the contract's "Stage clock" section, appended to [problems] as they are found broken. */
private class StageOrdering(
    private val users: Map<String, UserTurnStages>,
    private val problems: MutableList<String>,
) {
    fun checkUser(item: String, u: UserTurnStages) {
        before("$item: speech_start <= speech_end", u.speechStart, u.speechEnd)
        before("$item: speech_start <= first_partial", u.speechStart, u.firstPartial)
        before("$item: first_partial <= final_transcript", u.firstPartial, u.finalTranscript)
        before("$item: speech_end <= final_transcript", u.speechEnd, u.finalTranscript)
        if (u.speechStart == null && u.finalTranscript != null) {
            problems += "$item: final_transcript without speech_start"
        }
    }

    fun checkReply(r: ReplyStages) {
        val item = r.itemId
        before("$item: reply_started <= first_audio_out", r.replyStarted, r.firstAudioOut)
        before("$item: first_audio_out <= reply.done", r.firstAudioOut, r.done)
        before("$item: user speech_start <= reply_started", users[r.inReplyTo]?.speechStart, r.replyStarted)
        before("$item: reply_started <= barge_in_received", r.replyStarted, r.bargeInReceived)
        before("$item: barge_in_received <= audio_stopped", r.bargeInReceived, r.audioStopped)
        before("$item: last audio <= audio_stopped", r.lastAudioOut, r.audioStopped)
        before("$item: audio_stopped <= reply.done", r.audioStopped, r.done)
        if (interruptedWithoutStop(r)) problems += "$item: interrupted reply has no audio_stopped_ms"
    }

    private fun interruptedWithoutStop(r: ReplyStages): Boolean {
        val stopped = r.status == "INCOMPLETE" || r.status == "CANCELLED"
        val interrupted = r.bargeInReceived != null
        val unreported = r.audioStopped == null
        return interrupted && stopped && unreported
    }

    private fun before(label: String, earlier: Long?, later: Long?) {
        if (earlier == null || later == null) return
        if (earlier > later) problems += "$label violated ($earlier > $later)"
    }
}
