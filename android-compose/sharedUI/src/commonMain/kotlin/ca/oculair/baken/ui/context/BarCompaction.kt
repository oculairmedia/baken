package ca.oculair.baken.ui.context

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.compaction.CompactionDismissals
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.compaction.CompactionOutcome
import ca.oculair.baken.data.compaction.CompactionRequest
import ca.oculair.baken.data.compaction.key
import ca.oculair.baken.data.context.ContextBreakdownRequest
import ca.oculair.baken.data.context.formatContextPercent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_compact_action
import ca.oculair.baken.sharedui.resources.composer_compact_already
import ca.oculair.baken.sharedui.resources.composer_compact_busy
import ca.oculair.baken.sharedui.resources.composer_compact_cancel
import ca.oculair.baken.sharedui.resources.composer_compact_done
import ca.oculair.baken.sharedui.resources.composer_compact_failed
import ca.oculair.baken.sharedui.resources.composer_compact_unknown
import ca.oculair.baken.sharedui.resources.composer_compact_pending
import ca.oculair.baken.sharedui.resources.composer_compact_percent
import ca.oculair.baken.sharedui.resources.composer_compact_retry
import ca.oculair.baken.sharedui.resources.composer_compact_unsupported
import ca.oculair.baken.ui.components.foundation.LettaNoticeAction
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** One conversation's tap latch. Controller owns cross-surface exclusion. */
internal class BarCompaction(
    val deps: AgentContextCardDeps? = null,
    val request: CompactionRequest? = null,
    initial: Boolean? = null,
    private val save: (Boolean?) -> Unit = {},
) {
    var dismissed by mutableStateOf(initial)
    /** Completed requests no longer need warning treatment. */
    val succeeded: Boolean get() = outcome is CompactionOutcome.Compacted || outcome is CompactionOutcome.AlreadyCompact

    var waiting by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<CompactionOutcome?>(null)
        private set

    fun hidden(fraction: Float): Boolean {
        val critical = dismissed ?: return false
        return critical || fraction < CRITICAL
    }

    fun dismiss(fraction: Float) {
        if (running) return
        waiting = false
        dismissed = fraction >= CRITICAL
        save(dismissed)
    }

    fun tap() {
        if (running) return
        outcome = null
        waiting = !waiting
    }

    suspend fun runIfReady(replyActive: Boolean, compact: suspend () -> CompactionOutcome) {
        if (replyActive || !waiting) return
        waiting = false
        running = true
        try {
            outcome = compact()
            if (outcome is CompactionOutcome.Compacted) {
                dismissed = null
                save(null)
            }
        } finally {
            running = false
        }
    }

    fun clearResult() {
        outcome = null
    }

    private companion object {
        const val CRITICAL = 0.97f
    }
}

@Composable
private fun rememberBar(deps: AgentContextCardDeps, request: CompactionRequest?, dismissals: CompactionDismissals): BarCompaction {
    val key = request?.key
    val scope = rememberCoroutineScope()
    val bar = remember(deps, request, dismissals) {
        BarCompaction(deps, request) { value ->
            if (key != null) scope.launch { dismissals.save(key, value) }
        }
    }
    LaunchedEffect(bar) {
        if (key != null) dismissals.saved(key).collect { bar.dismissed = it }
    }
    return bar
}

internal val LocalCompaction = compositionLocalOf<BarCompaction?> { null }

/** Keep the pending request alive across card and composer disposal, but never across chats. */
@Composable
fun ProvideChatCompaction(deps: AgentContextCardDeps, focus: ContextConversationFocus, dismissals: CompactionDismissals,
    content: @Composable () -> Unit) {
    val request = focus.agentId?.let { CompactionRequest(AgentId(it), focus.conversationId?.let(::ConversationId)) }
    LaunchedEffect(dismissals) { dismissals.run() }
    val state = rememberBar(deps, request, dismissals)
    val controller = deps.compaction
    if (controller != null && request != null) {
        LaunchedEffect(state, state.waiting && !focus.turnRunning || state.running) {
            state.runIfReady(focus.turnRunning) { controller.compact(request) }
        }
        LaunchedEffect(state, state.outcome) {
            val result = state.outcome ?: return@LaunchedEffect
            if (result is CompactionOutcome.Failed) return@LaunchedEffect
            if (result is CompactionOutcome.Compacted) {
                deps.breakdown?.load(ContextBreakdownRequest(request.agentId, request.conversationId, null), force = true)
            }
            delay(4.seconds)
            state.clearResult()
        }
    }
    CompositionLocalProvider(LocalCompaction provides state, content = content)
}

@Composable
internal fun compactAction(state: BarCompaction): LettaNoticeAction? {
    val controller = state.deps?.compaction ?: return null
    val supported by controller.supported.collectAsState()
    val label = when {
        supported == false || state.running -> return null
        state.waiting -> Res.string.composer_compact_cancel
        state.outcome is CompactionOutcome.Failed -> Res.string.composer_compact_retry
        state.outcome == null -> Res.string.composer_compact_action
        else -> return null
    }
    return LettaNoticeAction(stringResource(label), state::tap)
}

@Composable
internal fun compactMessage(result: CompactionOutcome, max: Int?): String = when (result) {
    is CompactionOutcome.Compacted -> {
        val after = result.result.contextTokensAfter
        if (after != null && max != null) {
            stringResource(Res.string.composer_compact_percent, formatContextPercent(after.toFloat() / max))
        } else stringResource(Res.string.composer_compact_done)
    }
    is CompactionOutcome.AlreadyCompact -> stringResource(Res.string.composer_compact_already)
    CompactionOutcome.Busy -> stringResource(Res.string.composer_compact_busy)
    CompactionOutcome.Pending -> stringResource(Res.string.composer_compact_pending)
    CompactionOutcome.Unsupported -> stringResource(Res.string.composer_compact_unsupported)
    is CompactionOutcome.Failed -> if (result.message.isEmpty()) {
        stringResource(Res.string.composer_compact_unknown)
    } else stringResource(Res.string.composer_compact_failed, result.message)
}

/** Any visible or host-owned turn blocks compaction, including a remote tool run without local tokens. */
fun replyActive(local: Boolean, stop: ChatStop?, phaseBusy: Boolean): Boolean =
    local || phaseBusy || (stop != null && stop != ChatStop.Hidden)

@Composable
internal fun BarCompaction.checkingResult(): Boolean {
    val key = request?.key ?: return false
    return key in deps?.compaction?.checking?.collectAsState()?.value.orEmpty()
}
