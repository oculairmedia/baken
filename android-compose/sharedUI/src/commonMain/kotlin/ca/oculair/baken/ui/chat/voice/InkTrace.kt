package ca.oculair.baken.ui.chat.voice

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import ca.oculair.baken.data.voice.output.SpokenSegment
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetrySink
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetryValue
import ca.oculair.baken.ui.markdown.SpeechInk
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal class VisibleInk(val id: String, val ink: SpeechInk)

/** Sample drawing state only at playback transitions, never subscribe to frame ticks. */
internal class InkTrace {
    var visible by mutableStateOf<VisibleInk?>(null)
    private var last: Mark? = null

    suspend fun observe(handle: VoiceModeHandle, sink: VoiceTelemetrySink) {
        handle.state.map { it == VoiceModeState.Speaking }.distinctUntilChanged().collectLatest { speaking ->
            if (speaking) watch(handle, sink) else end(sink)
        }
    }

    private suspend fun watch(handle: VoiceModeHandle, sink: VoiceTelemetrySink) {
        val accepted = snapshotFlow { visible?.id }
        combine(handle.cardFeed.spokenSegments, accepted) { pieces, row -> pieces to row }
            .distinctUntilChangedBy { (pieces, row) ->
                val current = pieces.lastOrNull()
                Triple(current?.index, current?.durationKnown, row)
            }
            .collectLatest { (pieces, _) ->
                // Allow a newly accepted row to commit before sampling its layout.
                withFrameNanos { }
                val piece = pieces.lastOrNull() ?: return@collectLatest
                val mark = Mark(pieces.playingId(), visible?.id, piece.index, piece.durationKnown)
                if (mark != last) report(mark, pieces, sink)
            }
    }

    private fun report(mark: Mark, pieces: List<SpokenSegment>, sink: VoiceTelemetrySink) {
        val previous = last
        val event = when {
            previous == null -> "ink.started"
            previous.row != null && mark.row == null -> "ink.lost"
            else -> "ink.changed"
        }
        last = mark
        val ink = visible?.ink
        val count = ink?.progress?.value ?: 0
        val identified = pieces.count { it.messageId != null }
        val fields = mark.fields() + listOf(
            "identified" to VoiceTelemetryValue.Numeric(identified),
            "unidentified" to VoiceTelemetryValue.Numeric(pieces.size - identified),
            "spoken" to VoiceTelemetryValue.Numeric(count),
            "cleaned" to VoiceTelemetryValue.Numeric(ink?.index?.length ?: 0),
            "aligned" to VoiceTelemetryValue.Numeric(ink?.index?.alignment(count).code()),
        )
        sink.event("VoiceMode", event, fields)
    }

    private fun end(sink: VoiceTelemetrySink) {
        val mark = last ?: return
        last = null
        sink.event("VoiceMode", "ink.ended", mark.fields())
    }

    private data class Mark(val id: String?, val row: String?, val index: Int, val known: Boolean) {
        fun fields() = listOf(
            "messageId" to (id?.let { VoiceTelemetryValue.Text(it) } ?: VoiceTelemetryValue.Missing),
            "rowId" to (row?.let { VoiceTelemetryValue.Text(it) } ?: VoiceTelemetryValue.Missing),
            "piece" to VoiceTelemetryValue.Numeric(index),
            "durationKnown" to VoiceTelemetryValue.Numeric(known.code()),
            "accepted" to VoiceTelemetryValue.Numeric(when (row) { null -> 0; id -> 1; else -> 2 }),
        )
    }
}

private fun Boolean?.code(): Int = when (this) {
    null -> -1
    false -> 0
    true -> 1
}
