package ca.oculair.baken.ui.chat.surface.composer.actionseat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.model.MessageContentPart
import kotlin.time.TimeSource

private const val GuardMillis = 700L
private val ClockOrigin = TimeSource.Monotonic.markNow()
internal val LocalActionSeatClock = staticCompositionLocalOf<() -> Long> {
    { ClockOrigin.elapsedNow().inWholeMilliseconds }
}
internal val LocalActionSeatGuard = staticCompositionLocalOf<ActionSeatGuard?> { null }

/** What Send would send: its text and attachments. */
internal typealias SeatDraft = Pair<String, List<MessageContentPart.Image>>

/** Guards the old Stop target, independently of whether Stop was ever pressed. */
internal class ActionSeatGuard(private val clockMs: () -> Long) {
    private var stopGoneAt: Long? = null
    private var stoppedDraft: SeatDraft? = null

    fun stopDrawn(draft: SeatDraft) {
        stopGoneAt = null
        stoppedDraft = draft
    }

    fun stopGone() {
        stopGoneAt = clockMs()
    }

    fun blocksVoice(): Boolean {
        val goneAt = stopGoneAt ?: return false
        return clockMs() - goneAt < GuardMillis
    }

    fun blocksSend(draft: SeatDraft): Boolean {
        val previous = stoppedDraft ?: return false
        return draft == previous && blocksVoice()
    }
}

@Composable
internal fun ActionSeat(content: @Composable () -> Unit) {
    val clock = LocalActionSeatClock.current
    val guard = remember(clock) { ActionSeatGuard(clock) }
    CompositionLocalProvider(LocalActionSeatGuard provides guard, content = content)
}
