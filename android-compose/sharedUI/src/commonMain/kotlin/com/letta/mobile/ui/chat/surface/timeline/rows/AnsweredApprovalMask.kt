package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.model.UiApprovalRequest
import com.letta.mobile.data.runtime.binding
import kotlin.time.TimeSource

/**
 * How long a locally answered approval stays answered against stale "pending" frames. Matches the
 * reference desktop client: long enough for the answer's own echo to land, short enough that an
 * answer the host never received shows its card again.
 */
internal const val ANSWERED_APPROVAL_MASK_MS: Long = 15_000L

/**
 * Approval gates this page answered, each masked as answered for [maskMs]. Keys are
 * [answerMaskKey]s.
 *
 * Frames can arrive out of order: a snapshot taken before the answer landed still names the
 * request as pending, and without a mask the card would flash back to its actionable state just
 * after the person decided. [record] starts the mask when a decision is raised; [isMasked] holds the
 * card hidden until the mask lapses. The entries are snapshot state, so [expire] at the end of the
 * window recomposes the card if the request is truly still pending.
 */
@Stable
internal class AnsweredApprovalMask(
    private val maskMs: Long = ANSWERED_APPROVAL_MASK_MS,
    private val nowMs: () -> Long = ::monotonicNowMs,
) {
    private val answeredAtMs = mutableStateMapOf<String, Long>()

    /** The person answered the gate [key] just now. */
    fun record(key: String) {
        answeredAtMs[key] = nowMs()
    }

    /** True while [key] was answered less than [maskMs] ago. */
    fun isMasked(key: String): Boolean = remainingMs(key) > 0L

    /** What is left of [key]'s mask; 0 when it is not masked. */
    fun remainingMs(key: String): Long {
        val answeredAt = answeredAtMs[key] ?: return 0L
        return (maskMs - (nowMs() - answeredAt)).coerceAtLeast(0L)
    }

    /** Drops [key]'s mask once its window has lapsed, so a still-pending card shows again. */
    fun expire(key: String) {
        if (!isMasked(key)) answeredAtMs.remove(key)
    }
}

/** The page's mask; null outside a timeline, where answers are not masked. */
internal val LocalAnsweredApprovalMask = staticCompositionLocalOf<AnsweredApprovalMask?> { null }

/**
 * The key [this] card is masked under: the request and the gate it is drawn for. A request with
 * parallel calls is answered one gate at a time, so answering one gate never hides the next.
 */
internal val UiApprovalRequest.answerMaskKey: String get() = "$requestId#${details?.binding}"

private val MaskClockOrigin = TimeSource.Monotonic.markNow()

private fun monotonicNowMs(): Long = MaskClockOrigin.elapsedNow().inWholeMilliseconds
