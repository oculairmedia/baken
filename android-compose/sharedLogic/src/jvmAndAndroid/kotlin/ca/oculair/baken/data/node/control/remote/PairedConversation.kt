package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.chat.branch.ConversationHolder
import ca.oculair.baken.data.chat.branch.HolderPrompt
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHost
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/** One open chat. A replacement dial, receipt, redirect or view retires the selection, never replays input. */
internal class PairedConversation(
    private val scope: CoroutineScope,
    private val origin: HolderOrigin,
    updates: StateFlow<MoveUpdate?>,
) : ConversationHolder {
    override val state = MutableStateFlow<HolderPrompt?>(null)
    private var offer: Offer? = null
    private var attachment: Job? = null
    private var active: HolderOrigin.HolderTurn? = null
    private var attachedScope: CoroutineScope? = null

    private class Offer(val epoch: ControlEpoch, val choices: List<ConfirmedHost>)

    init {
        scope.launch {
            val moves = updates.map { it?.takeIf { move -> move.agent == origin.agent } }.distinctUntilChanged()
            val refusals = origin.handle.refusedDraft.map { origin.refused() }.filterNotNull().map { Unit }.onStart { emit(Unit) }
            combine(moves, refusals, origin.receipts) { _, _, hosts -> hosts }.collectLatest { hosts ->
                attachment?.cancelAndJoin()
                offer = null
                state.value = null
                val epoch = runCatchingCancellable { origin.redirect() }.getOrNull() ?: return@collectLatest
                offer = Offer(epoch, origin.options(hosts))
                show()
            }
        }
    }

    private fun show(selected: String? = null, busy: Boolean = false, error: Boolean = false) {
        val endpoints = offer?.choices?.map { it.nodeId.value } ?: return
        state.value = HolderPrompt(endpoints, selected, busy, error, origin.refused()?.input?.text)
    }

    override fun select(endpoint: String) {
        val selection = offer ?: return
        val target = selection.choices.singleOrNull { it.nodeId.value == endpoint } ?: return
        if (attachment?.isActive == true) return
        show(busy = true)
        attachment = scope.launch {
            try {
                runCatchingCancellable {
                    origin.attach(target, selection.epoch) { turn -> keep(turn, endpoint) }
                }
            } finally {
                if (offer === selection && kotlinx.coroutines.currentCoroutineContext().isActive) show(error = true)
            }
        }
    }

    private suspend fun keep(turn: HolderOrigin.HolderTurn, endpoint: String) = coroutineScope {
        active = turn
        attachedScope = this
        show(endpoint)
        try {
            turn.awaitLoss()
        } finally {
            attachedScope = null
            active = null
        }
    }

    override suspend fun awaitQueueAttachment(target: String): String? {
        // Selecting a core is not consent to dial a transport endpoint. Wait for explicit Verify.
        val prompt = withTimeoutOrNull(2.minutes) { state.first { it?.selected != null || it?.error == true } }
        if (prompt?.selected == null) return "Verify the paired destination before resuming"
        val turn = active ?: return "The paired destination disconnected"
        val owner = attachedScope ?: return "The paired destination disconnected"
        turn.routeQueuedMessages(target, owner)
        return null
    }

    override fun detach() {
        attachment?.cancel()
        show()
    }

    override fun send(text: String, accepted: () -> Unit) {
        val turn = active ?: return
        val view = state.value ?: return
        val endpoint = view.selected ?: return
        if (view.busy || text.isBlank()) return
        show(endpoint, busy = true)
        attachedScope?.launch {
            val saved = runCatchingCancellable { turn.submit(text) }.getOrDefault(false)
            if (active === turn) {
                if (saved) accepted()
                show(endpoint, error = !saved)
            }
        }
    }
}
