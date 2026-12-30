package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.chat.stop.RunningReplyStop
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.flow.DerivedStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal sealed interface StopButton {
    data object Hidden : StopButton
    data class Offered(val handle: DisplayedStop) : StopButton
    data class Stopping(val handle: DisplayedStop) : StopButton
}

/** Session-scoped. Serialize evidence and presses, but never block observation on an RPC. */
internal class StopController(private val scope: CoroutineScope, availability: Flow<StopAvailability>) {
    private val button = MutableStateFlow<StopButton>(StopButton.Hidden)
    val state = button.asStateFlow()
    private val refusals = Channel<StopAnswer.Refused>(Channel.UNLIMITED)
    val notices = refusals.receiveAsFlow()
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val sending = mutableMapOf<DisplayedStop, CompletableDeferred<StopAnswer>>()
    private val joiningHolds = mutableMapOf<DisplayedStop, suspend (Boolean) -> Unit>()
    private val observed = MutableStateFlow<StopAvailability?>(null)
    private var visible: StopAvailability = StopAvailability.Idle
    private var stopping: DisplayedStop? = null
    private var retry: Pair<DisplayedStop, RequestId>? = null

    init {
        scope.launch {
            try {
                for (applyEvent in events) applyEvent()
            } finally {
                events.cancel()
                refusals.close()
            }
        }
        scope.launch { availability.collect { events.send { observe(it) } } }
    }

    fun press(handle: DisplayedStop, hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)? = null) {
        events.trySend { begin(handle, hold) }
    }

    suspend fun stopRunning(): RunningReplyStop {
        val handle = when (val shown = state.value) {
            is StopButton.Offered -> shown.handle
            is StopButton.Stopping -> shown.handle
            StopButton.Hidden -> return if (observed.value == StopAvailability.Idle) {
                RunningReplyStop.Idle
            } else {
                RunningReplyStop.Unknown
            }
        }
        val answer = CompletableDeferred<StopAnswer>(scope.coroutineContext[Job])
        if (events.trySend { begin(handle, null, answer) }.isFailure) return RunningReplyStop.Unknown
        return when (answer.await()) {
            StopAnswer.Accepted -> RunningReplyStop.Accepted
            StopAnswer.Pending -> RunningReplyStop.Pending
            StopAnswer.Stale -> RunningReplyStop.Stale
            is StopAnswer.Refused -> RunningReplyStop.Refused
        }
    }

    private fun observe(next: StopAvailability) {
        when (next) {
            StopAvailability.Idle -> clear()
            is StopAvailability.Offered -> {
                if (next.handle != stopping && next.handle != retry?.first) clear()
                if (retry != null) stopping = null
            }
            is StopAvailability.Unknown -> {
                if ((stopping ?: retry?.first)?.endpoint != next.endpoint) clear()
                if (visible != next) refresh(next)
            }
        }
        visible = next
        observed.value = next
        render()
    }

    private fun clear() {
        stopping = null
        retry = null
    }

    private fun render() {
        val offer = visible as? StopAvailability.Offered
        button.value = stopping?.let { StopButton.Stopping(it) }
            ?: offer?.let { StopButton.Offered(it.handle) }
            ?: StopButton.Hidden
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun begin(
        handle: DisplayedStop,
        hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)?,
        waiter: CompletableDeferred<StopAnswer>? = null,
    ) {
        val existing = sending[handle]
        if (existing != null || handle == stopping) {
            join(handle, existing, hold, waiter)
            return
        }
        val completion = CompletableDeferred<StopAnswer>(scope.coroutineContext[Job])
        sending[handle] = completion
        if (waiter != null) scope.launch { waiter.complete(completion.await()) }
        val current = visible == StopAvailability.Offered(handle)
        val key = retry?.takeIf { it.first == handle }?.second ?: RequestId(Uuid.random().toString())
        if (current) {
            retry = null
            stopping = handle
            render()
        }
        scope.launch {
            val settle = hold?.invoke(handle.conversation)
            val answer = handle.endpoint.stop(handle.agent, handle.conversation, handle.turn, key)
            settle?.invoke(answer.keepsHold())
            events.send {
                val joinedHold = joiningHolds.remove(handle)
                joinedHold?.invoke(answer.keepsHold())
                finish(handle, key, answer, notify = waiter == null || joinedHold != null)
                completion.complete(answer)
            }
        }
    }

    private suspend fun join(
        handle: DisplayedStop,
        existing: CompletableDeferred<StopAnswer>?,
        hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)?,
        waiter: CompletableDeferred<StopAnswer>?,
    ) {
        val settled = if (retry?.first == handle) StopAnswer.Pending else StopAnswer.Accepted
        if (hold != null && handle !in joiningHolds) {
            val settle = hold(handle.conversation)
            if (existing == null) settle(settled.keepsHold()) else joiningHolds[handle] = settle
        }
        if (waiter != null) scope.launch { waiter.complete(existing?.await() ?: settled) }
    }

    private fun finish(handle: DisplayedStop, key: RequestId, answer: StopAnswer, notify: Boolean) {
        sending.remove(handle)
        if (handle != stopping) return
        when (answer) {
            StopAnswer.Accepted -> Unit
            StopAnswer.Pending, StopAnswer.Stale -> {
                if (answer == StopAnswer.Pending) retry = handle to key else clear()
                val target = StopAvailability.Unknown(handle.agent to handle.conversation, handle.endpoint)
                if (answer == StopAnswer.Stale) visible = target
                refresh(target, retry)
            }
            is StopAnswer.Refused -> {
                clear()
                if (notify) refusals.trySend(answer)
            }
        }
        render()
    }

    private fun refresh(target: StopAvailability.Unknown, pending: Pair<DisplayedStop, RequestId>? = null) {
        scope.launch {
            val (agent, conversation) = target.route
            runCatching { target.endpoint.resync(agent, conversation) }.getOrElse {
                currentCoroutineContext().ensureActive()
                return@launch
            }
            // A confirmed unchanged turn produces no StateFlow emission. Match this attempt, not just its reused key.
            if (pending != null) events.send {
                if (pending === retry && visible == StopAvailability.Offered(pending.first)) observe(visible)
            }
        }
    }
}

internal fun StopController.chatStop(hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)? = null) =
    DerivedStateFlow(state.map { control(it, hold) }) { control(state.value, hold) }

private fun StopController.control(
    button: StopButton,
    hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)?,
): ChatStop =
    when (button) {
        StopButton.Hidden -> ChatStop.Hidden
        is StopButton.Stopping -> ChatStop.Stopping
        is StopButton.Offered -> ControllerStopOffer(button.handle, this, hold)
    }

private data class ControllerStopOffer(
    private val handle: DisplayedStop,
    private val controller: StopController,
    private val hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)?,
) : ChatStop.Offered {
    override fun press() = controller.press(handle, hold)
}

private fun StopAnswer.keepsHold() = this == StopAnswer.Accepted || this == StopAnswer.Pending
