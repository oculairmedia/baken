package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.VoiceActionDecision
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.engine.VoiceCancelOutcome
import ca.oculair.baken.data.voice.host.client.turn.HostAgentRef
import ca.oculair.baken.data.voice.host.client.turn.HostConversationRef
import ca.oculair.baken.data.voice.host.client.turn.HostTurnException
import ca.oculair.baken.data.voice.host.client.turn.HostTurnItem
import ca.oculair.baken.data.voice.host.client.turn.HostTurnLink
import ca.oculair.baken.data.voice.host.client.turn.HostTurnRequest
import ca.oculair.baken.data.voice.host.client.turn.ReplyKind
import ca.oculair.baken.data.voice.host.client.turn.TriageRoute
import ca.oculair.baken.data.voice.host.client.turn.TurnEnd
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/** What the host decided about a turn, from the frames before its reply. */
sealed interface TurnTriage {
    /** The turn this is about. */
    val turn: VoiceTurnRef

    /** The host triaged the turn. */
    data class Decided(
        override val turn: VoiceTurnRef,
        /** Where the turn goes. */
        val route: TriageRoute,
        /** The host wants this turn's audio to seed a call. */
        val wantsSeedAudio: Boolean = false,
        /** A typed quick-action result, when the route is a quick action. */
        val action: VoiceActionDecision? = null,
        /** A short acknowledgement the host chose to say before a call opens (an escalating turn only). */
        val ack: VoiceText? = null,
        /** The agent and conversation the host bound the turn to; null when it never accepted it. */
        val binding: TurnBinding? = null,
    ) : TurnTriage

    /** The turn ended or failed before the host decided: [code] says why (null: it ended without a decision). */
    data class Failed(
        override val turn: VoiceTurnRef,
        /** Why the turn could not be decided; null when the host simply ended it. */
        val code: VoiceErrorCode?,
    ) : TurnTriage
}

/** Where the host created a turn. */
data class TurnBinding(
    /** The agent. */
    val agent: HostAgentRef,
    /** The conversation. */
    val conversation: HostConversationRef,
)

/** One piece of a turn's reply as the responder consumes it. */
internal sealed interface TurnText {
    /** One host sentence, whole. */
    data class Sentence(val kind: ReplyKind, val text: VoiceText, val messageId: VoiceTimelineId? = null) : TurnText

    /** The turn is over: how it ended, or why it failed. */
    data class End(val end: TurnEnd?, val failure: VoiceErrorCode?) : TurnText
}

/**
 * The hands-free pipeline's turns in flight, shared by its ear, responder and mouth: the ear starts
 * a turn and learns the host's decision, the responder follows what the host says afterwards, and the
 * mouth plays the speech the host streamed with it. All three read ONE stream per turn
 * ([HostTurnLink.startTurn]), which [open] collects in the scope it was built with, from the start;
 * nothing is polled or timed here, and a turn nobody reads any more is released by [forget] (or by
 * cancelling it).
 *
 * The host sends a turn's frames in a fixed order: accepted, decision, the quick action or the ack,
 * then reply text and speech. [open] settles at the decision, except for the routes whose spoken
 * part follows it (an escalation's ack, a quick action's result), where it settles once that part
 * has arrived or the turn ended. Reply text reaches the responder as whole host sentences, in order,
 * so the mouth can match each sentence the loop speaks to the audio the host sent for it.
 */
class HostTurns(
    private val link: HostTurnLink,
    private val scope: CoroutineScope,
) {
    private val lock = SynchronizedObject()
    private val turns = LinkedHashMap<VoiceTurnRef, TurnStream>()

    /** Whether the host has sent speech for any turn of this session: a host that never has leaves speaking to the device. */
    @Volatile
    internal var hostSpeaks: Boolean = false
        private set

    /**
     * Starts [request] and suspends until the host has decided it, or the turn has ended or failed
     * first. The rest of its text and speech stay available through [sentences] and [speech] until
     * [forget]. A failure to start the stream is a [TurnTriage.Failed], never a throw.
     */
    suspend fun open(request: HostTurnRequest): TurnTriage {
        val stream = TurnStream(request.turn)
        val evicted = synchronized(lock) {
            turns[request.turn] = stream
            // Bounded, not timed: only the latest few turns can still be read (a spoken one, its follow-up).
            val old = turns.keys.take((turns.size - MAX_TURNS).coerceAtLeast(0))
            old.mapNotNull { turns.remove(it) }
        }
        evicted.forEach { it.release() }
        val items = link.startTurn(request).onEach { if (it is HostTurnItem.Speech) hostSpeaks = true }
        stream.job = scope.launch { stream.pump(items) }
        return stream.triage.await()
    }

    /**
     * The turn's reply sentences, then its end, for the one reader that claims them; null for a turn that is
     * not open or whose text was already claimed (a retry of that reply then triages a turn of its own).
     */
    internal fun sentences(turn: VoiceTurnRef): Flow<TurnText>? = find(turn)?.claimText()

    /**
     * The audio the host sent for the sentence [text] of [turn]: the first sentence not yet played
     * whose words are [text]'s, else the next one in order; null when the turn is unknown or has no
     * unplayed sentence. A sentence whose audio the host could not replay yields an empty flow.
     */
    fun speech(turn: VoiceTurnRef, text: VoiceText): Flow<PcmChunk>? = find(turn)?.take(text)

    /** Stops [turn]: its stream is cancelled (which cancels it on the host) and the host is asked to confirm the stop. */
    suspend fun cancel(turn: VoiceTurnRef): VoiceCancelOutcome {
        val stream = find(turn) ?: return VoiceCancelOutcome.ALREADY_FINISHED
        if (stream.finished) return VoiceCancelOutcome.ALREADY_FINISHED
        stream.job?.cancel()
        stream.finish(null, VoiceErrorCode.CANCELLED)
        val outcome = runCatching { link.cancelTurn(turn) }
        val error = outcome.exceptionOrNull()
        if (error is CancellationException) throw error
        return outcome.getOrDefault(VoiceCancelOutcome.UNRESPONSIVE)
    }

    /** Lets go of [turn] once nothing reads it any more. */
    fun forget(turn: VoiceTurnRef) {
        synchronized(lock) { turns.remove(turn) }?.release()
    }

    private companion object {
        const val MAX_TURNS = 8
    }

    private fun find(turn: VoiceTurnRef): TurnStream? = synchronized(lock) { turns[turn] }

    /** One turn's stream, split into the decision, the reply text and the speech by sentence. */
    private class TurnStream(val turn: VoiceTurnRef) {
        private val gate = SynchronizedObject()
        val triage = CompletableDeferred<TurnTriage>()

        // overflow: one entry per host sentence of one turn's reply (bounded by the host's reply length), read by the responder.
        val text = Channel<TurnText>(Channel.UNLIMITED)
        var job: Job? = null

        @Volatile
        var finished = false
            private set
        private var audioFailure: HostTurnException? = null
        private val claimed = atomic(false)
        private var binding: TurnBinding? = null
        private var pending: TurnTriage.Decided? = null
        private val sentences = ArrayList<Sentence>()
        private val audio = HashMap<Int, Channel<PcmChunk>>()
        private var current: Int? = null

        /** A host sentence the mouth may still play. */
        private class Sentence(val ordinal: Int, val text: VoiceText, var played: Boolean = false)

        suspend fun pump(items: Flow<HostTurnItem>) {
            try {
                items.collect { dispatch(it) }
                finish(null, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HostTurnException) {
                finish(null, failure.code)
            } catch (_: Exception) {
                finish(null, VoiceErrorCode.ENGINE_FAILED)
            } finally {
                // A stream that was cancelled still settles whoever waits on its decision or its text.
                finish(null, VoiceErrorCode.CANCELLED)
            }
        }

        private fun dispatch(item: HostTurnItem) {
            when (item) {
                is HostTurnItem.Accepted -> synchronized(gate) { binding = TurnBinding(item.agent, item.conversation) }
                is HostTurnItem.Decision -> decided(item)
                is HostTurnItem.QuickAction -> settle { it.copy(action = item.action) }
                is HostTurnItem.Done -> finish(item.end, null)
                is HostTurnItem.Transcript -> Unit
                else -> spoken(item)
            }
        }

        /** The reply's part of the turn: its sentences and their audio. */
        private fun spoken(item: HostTurnItem) {
            when (item) {
                is HostTurnItem.ReplyText -> reply(item)
                is HostTurnItem.Speech -> speech(item)
                is HostTurnItem.SpeechGap -> channel(item.segment).close()
                else -> Unit
            }
        }

        /** Escalations and quick actions wait for the part of the turn that follows the decision. */
        private fun decided(item: HostTurnItem.Decision) {
            val decision = TurnTriage.Decided(turn, item.route, item.wantsSeedAudio, binding = binding)
            val waits = item.route == TriageRoute.ESCALATE || item.route == TriageRoute.QUICK_ACTION
            if (waits) synchronized(gate) { pending = decision } else triage.complete(decision)
        }

        /** Completes the decision that was waiting, with [change] applied to it. */
        private fun settle(change: (TurnTriage.Decided) -> TurnTriage.Decided) {
            val waiting = synchronized(gate) { pending.also { pending = null } } ?: return
            triage.complete(change(waiting))
        }

        private fun reply(item: HostTurnItem.ReplyText) {
            if (item.text.isBlank) return
            synchronized(gate) { sentences += Sentence(item.segment, item.text) }
            val waiting = synchronized(gate) { pending }
            // An escalation's only spoken part is its acknowledgement: it goes with the decision, not the reply.
            if (waiting != null && waiting.route == TriageRoute.ESCALATE) {
                settle { it.copy(ack = item.text) }
                return
            }
            settle { it }
            text.trySend(TurnText.Sentence(item.kind, item.text, item.messageId))
        }

        private fun speech(item: HostTurnItem.Speech) {
            val previous = synchronized(gate) { current.also { current = item.segment } }
            if (previous != null && previous != item.segment) channel(previous).close()
            channel(item.segment).trySend(item.audio)
        }

        private fun channel(ordinal: Int): Channel<PcmChunk> {
            // overflow: one sentence's audio (its text is bounded by the host), read once by the mouth as it plays.
            val made = synchronized(gate) { audio.getOrPut(ordinal) { Channel(Channel.UNLIMITED) } }
            if (finished) made.close(audioFailure)
            return made
        }

        /** The turn is over (or failed): a decision still open is settled, and every reader is released. */
        fun finish(end: TurnEnd?, failure: VoiceErrorCode?) {
            synchronized(gate) {
                if (finished) return
                // Only a clean end without audio invites the device to read the sentence. An agent that did not answer in
                // time is reported as timed out (TriageResponder), so what little it wrote is not read aloud either.
                val unspoken = failure ?: VoiceErrorCode.TIMED_OUT.takeIf { end == TurnEnd.AGENT_UNAVAILABLE }
                audioFailure = unspoken?.let { HostTurnException(it) }
                finished = true
            }
            val waiting = synchronized(gate) { pending.also { pending = null } }
            triage.complete(waiting ?: TurnTriage.Failed(turn, failure))
            text.trySend(TurnText.End(end, failure))
            text.close()
            synchronized(gate) { audio.values.toList() }.forEach { it.close(audioFailure) }
        }

        /** The reply text for its one reader; null once it was claimed. */
        fun claimText(): Flow<TurnText>? = if (claimed.compareAndSet(expect = false, update = true)) text.receiveAsFlow() else null

        /** Nothing reads this turn any more: its stream is cancelled and every reader released. */
        fun release() {
            job?.cancel()
            finish(null, VoiceErrorCode.CANCELLED)
        }

        fun take(words: VoiceText): Flow<PcmChunk>? {
            val ordinal = synchronized(gate) {
                val next = sentences.firstOrNull { !it.played && it.text.value == words.value } ?: sentences.firstOrNull { !it.played }
                next?.also { it.played = true }?.ordinal
            }
            return ordinal?.let { channel(it).receiveAsFlow() }
        }
    }
}
