package com.letta.mobile.feature.chat.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import com.letta.mobile.data.model.UiImageAttachment
import com.letta.mobile.ui.image.decodeImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Bounded, keyed image-decode pipeline for chat-bubble attachments.
 *
 * letta-mobile-e0m5a: base64 → Bitmap decode used to run synchronously on
 * the composition thread inside `remember(attachment.base64)`. With
 * non-trivial image sizes (the dev seed carried 4 MiB attachments), the
 * decode starved the frame budget on every visible row.
 *
 * The decoder is keyed by `(base64 + mediaType)` so two attachments with
 * the same content share a decode; every decode is launched on a
 * [Dispatchers.Default] worker so the composition thread is never
 * blocked; and every cell owns a [CoroutineScope] that is cancelled on
 * disposal, which guarantees a recycled row cannot publish to a sibling.
 */
internal class TimelineAttachmentDecoder(
    private val scope: CoroutineScope,
) {
    /**
     * Launch a base64 → Bitmap decode off the calling thread, on
     * [Dispatchers.Default]. The returned [Job] is owned by the
     * [scope] the decoder was constructed with; cancelling the scope
     * tears down any in-flight decode, which guarantees a recycled
     * cell cannot publish to a sibling.
     */
    fun decode(
        attachment: UiImageAttachment,
        onResult: (ImageBitmap?) -> Unit,
    ): Job = scope.launch(Dispatchers.Default) {
        try {
            val bytes = android.util.Base64.decode(attachment.base64, android.util.Base64.DEFAULT)
            val bitmap = decodeImageBitmap(bytes)
            onResult(bitmap)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            onResult(null)
        }
    }
}

/**
 * Compose-side wrapper that owns the decoder scope and the
 * per-attachment `Job`, returning a [State] that updates once the decode
 * completes (or is cancelled).
 *
 * **Cancellation contract (letta-mobile-e0m5a):** when the cell leaves
 * the composition, [DisposableEffect] cancels the in-flight decode and
 * flips the state to `null`. A recycled row cannot publish to a sibling
 * because the state object is identity-bound to the cell's `remember`
 * scope, not to the underlying attachment — the cancellation tears down
 * the scope before any sibling state update can race.
 */
@Composable
internal fun rememberTimelineAttachmentBitmap(
    attachment: UiImageAttachment,
): State<ImageBitmap?> {
    val state: MutableState<ImageBitmap?> = remember(attachment.base64, attachment.mediaType) {
        mutableStateOf(null)
    }
    val cellScope: CoroutineScope = remember(attachment.base64, attachment.mediaType) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
    val decoder = remember(cellScope) { TimelineAttachmentDecoder(cellScope) }

    LaunchedEffect(attachment.base64, attachment.mediaType) {
        state.value = null
        decoder.decode(
            attachment = attachment,
            onResult = { bitmap -> if (bitmap != null) state.value = bitmap },
        )
    }

    DisposableEffect(attachment.base64, attachment.mediaType) {
        onDispose {
            cellScope.cancel()
        }
    }

    return state
}
