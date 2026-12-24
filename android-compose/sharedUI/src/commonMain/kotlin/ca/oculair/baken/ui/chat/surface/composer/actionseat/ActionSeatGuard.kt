package ca.oculair.baken.ui.chat.surface.composer.actionseat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.chat.stop.ChatStop
import kotlin.time.TimeSource

private const val GuardMillis = 700L
private val ClockOrigin = TimeSource.Monotonic.markNow()
internal val LocalActionSeatClock = staticCompositionLocalOf<() -> Long> {
    { ClockOrigin.elapsedNow().inWholeMilliseconds }
}
internal val LocalActionSeatGuard = staticCompositionLocalOf<ActionSeatGuard?> { null }

/** What Send would send, compared by value: its text and its attachments. */
internal data class SeatDraft(private val text: String, private val attachments: List<*>)

/** Guards the old Stop target, independently of whether Stop was ever pressed. */
internal class ActionSeatGuard(private val clockMs: () -> Long) {
    private var stopGoneAt: Long? = null
    private var stoppedDraft: SeatDraft? = null

    // Hidden and Stopping can remove the offer without replacing it. Keep its last drawn boundary.
    private var lastOffer: ChatStop.Offered? = null
    private var offerLeftAt: Long? = null
    private var replacedOfferLeftAt: Long? = null

    fun offerDrawn(offer: ChatStop.Offered) {
        if (offer != lastOffer) replacedOfferLeftAt = offerLeftAt
        lastOffer = offer
    }

    fun offerGone() {
        offerLeftAt = clockMs()
    }

    fun blocksPress(offer: ChatStop.Offered?, draft: SeatDraft?): Boolean {
        if (offer != null) return offer == lastOffer && recently(replacedOfferLeftAt)
        return draft != null && blocksSend(draft)
    }

    fun stopDrawn(draft: SeatDraft) {
        stopGoneAt = null
        stoppedDraft = draft
    }

    fun stopGone() {
        stopGoneAt = clockMs()
    }

    fun blocksVoice(): Boolean = recently(stopGoneAt)

    private fun recently(leftAt: Long?): Boolean {
        return leftAt != null && clockMs() - leftAt < GuardMillis
    }

    private fun blocksSend(draft: SeatDraft): Boolean {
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

/** Tracks an offer only while the control displaying it is composed. */
@Composable
internal fun TrackStopOffer(offer: ChatStop.Offered?) {
    val guard = LocalActionSeatGuard.current ?: return
    if (offer == null) return
    DisposableEffect(guard, offer) {
        guard.offerDrawn(offer)
        onDispose { guard.offerGone() }
    }
}

/** A legacy host has no reply handle; its same callback is the same offer. */
internal data class LegacyStopOffer(private val onPress: () -> Unit) : ChatStop.Offered {
    override fun press() = onPress()
}
