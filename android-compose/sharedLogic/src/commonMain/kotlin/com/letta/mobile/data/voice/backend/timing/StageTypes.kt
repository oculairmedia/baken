package com.letta.mobile.data.voice.backend.timing

import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import kotlin.jvm.JvmInline

/** A point on the plugin clock: whole milliseconds since the plugin received `session.open`. Never wall time. */
@JvmInline
internal value class StageMs(val value: Long) : Comparable<StageMs> {
    override fun compareTo(other: StageMs): Int = value.compareTo(other.value)

    /** Milliseconds from [earlier] to this stage; negative when this stage came first. */
    fun since(earlier: StageMs): Long = value - earlier.value
}

/** The stage marks of the contract's "Stage clock" section, plus the two the ordering rules also name. */
internal enum class Stage(val wire: String) {
    /** The plugin confirmed the user began speaking. */
    SPEECH_START("speech_start"),

    /** The first words of the user's turn were written. */
    FIRST_PARTIAL("first_partial"),

    /** The plugin decided the user finished. */
    SPEECH_END("speech_end"),

    /** The authoritative text of the turn was written. */
    FINAL_TRANSCRIPT("final_transcript"),

    /** The first reply token was produced or the backend decided to answer. */
    REPLY_STARTED("reply_started"),

    /** The first chunk of reply audio was written. */
    FIRST_AUDIO_OUT("first_audio_out"),

    /** The last chunk of reply audio was written (not a mark of its own: bounds the stop). */
    LAST_AUDIO_OUT("last_audio_out"),

    /** The plugin has the interruption. */
    BARGE_IN_RECEIVED("barge_in_received"),

    /** No more audio of the item leaves the plugin after this. */
    AUDIO_STOPPED("audio_stopped_after_barge_in"),

    /** The reply ended (not a mark of its own: bounds the other reply marks). */
    REPLY_DONE("reply.done"),

    /** The plugin wrote `ended`. */
    ENDED("ended"),
}

/** One stage and when it happened ([at] null: it did not). */
internal class StageMark(val stage: Stage, val at: StageMs?)

/** Which invariant a [StageViolation] breaks. */
internal enum class ViolationKind {
    /** A plugin event that must carry `t_ms` had none. */
    MISSING_STAMP,

    /** A stamp below zero. */
    NEGATIVE_STAMP,

    /** A stamp earlier than one already seen. */
    CLOCK_WENT_BACK,

    /** Two stages happened in the wrong order. */
    OUT_OF_ORDER,

    /** A partial transcript written after the item's final transcript. */
    PARTIAL_AFTER_FINAL,

    /** A final transcript with no speech start. */
    TRANSCRIPT_WITHOUT_SPEECH_START,

    /** An interrupted reply that did not report when its audio stopped. */
    INTERRUPTED_WITHOUT_AUDIO_STOPPED,

    /** `ended` stamped before the last event of the call. */
    ENDED_BEFORE_LAST_STAMP,
}

/** One broken ordering invariant: what broke, for which item, between which stages, on which event. */
internal data class StageViolation(
    val kind: ViolationKind,
    val item: LiveItemId? = null,
    val earlier: Stage? = null,
    val later: Stage? = null,
    val event: BackendEventType? = null,
) {
    override fun toString(): String =
        "$kind(item=${item?.value}, earlier=${earlier?.wire}, later=${later?.wire}, event=${event?.wire})"
}
