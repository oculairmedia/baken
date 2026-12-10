package com.letta.mobile.data.voice.backend.timing

import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr

/** The backend and call a [StageTelemetry] reports for: names only, so two backends compare on the same events. */
internal class StageScope(val backend: String, val call: String)

/**
 * Records the plugin's own stage stamps into the voice telemetry so backends compare on latency: one `live.stage` event per
 * stage per call, the first time the stage happens, carrying the plugin-clock `tMs` the plugin wrote (never a host reading) and
 * the item it belongs to. Nothing but ids, stage names and milliseconds is recorded: no text, audio or persona. It reads each
 * [BackendEvent] as it arrives; it has no timer and no clock of its own. One reader calls [observe] in event order.
 */
internal class StageTelemetry(private val scope: StageScope) {
    private val seen = mutableSetOf<Stage>()

    /** Reports the stage [event] marks, if it is the first of that stage in this call. */
    fun observe(event: BackendEvent) {
        val at = event.tMs ?: return
        val item = event.itemId ?: event.replyItemId
        val stage = STAGE_OF[event.type]
        when {
            stage != null -> report(stage, at, item.takeIf { event.type != BackendEventType.ENDED })
            event.type == BackendEventType.REPLY_DONE -> event.audioStoppedMs?.let { report(Stage.AUDIO_STOPPED, it, item) }
        }
    }

    private fun report(stage: Stage, at: Long, item: String?) {
        if (!seen.add(stage)) return
        Telemetry.event(
            TAG, EVENT, "backend" attr scope.backend, "callId" attr scope.call, "stage" attr stage.wire,
            "tMs" attr at, "itemId" attr item,
        )
    }

    /** The telemetry tag and event name a latency comparison filters on. */
    companion object {
        private val STAGE_OF = mapOf(
            BackendEventType.USER_SPEECH_STARTED to Stage.SPEECH_START,
            BackendEventType.USER_TRANSCRIPT_PARTIAL to Stage.FIRST_PARTIAL,
            BackendEventType.USER_SPEECH_ENDED to Stage.SPEECH_END,
            BackendEventType.USER_TRANSCRIPT_FINAL to Stage.FINAL_TRANSCRIPT,
            BackendEventType.REPLY_STARTED to Stage.REPLY_STARTED,
            BackendEventType.REPLY_AUDIO to Stage.FIRST_AUDIO_OUT,
            BackendEventType.BARGE_IN to Stage.BARGE_IN_RECEIVED,
            BackendEventType.ENDED to Stage.ENDED,
        )

        /** The tag of every voice backend telemetry event. */
        const val TAG: String = "VoiceBackend"

        /** The name of a stage event. */
        const val EVENT: String = "live.stage"
    }
}
