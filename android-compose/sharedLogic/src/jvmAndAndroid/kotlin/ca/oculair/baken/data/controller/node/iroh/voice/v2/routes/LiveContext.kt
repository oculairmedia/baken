package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.LIVE_CONTEXT_ROWS
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.LiveMeta
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.security.MessageDigest
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface LiveContextResult {
    data class Ready(val context: LiveContext) : LiveContextResult
    data class Unavailable(val reason: String) : LiveContextResult {
        /** A missing or late handoff never stops a call; a revoked authorization or a failed send does. */
        val degradable: Boolean get() = reason == "preparation_failed" || reason == "preparation_timeout"
    }
}

internal class LiveContextSlot {
    private val prepared = CompletableDeferred<LiveContext?>()
    private val claimed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun publish(context: LiveContext?): Boolean = prepared.complete(context)
    fun cancel() { prepared.cancel() }
    suspend fun take(): LiveContextResult {
        check(claimed.compareAndSet(false, true))
        val result = withTimeoutOrNull(900) {
            val context = prepared.await() ?: return@withTimeoutOrNull LiveContextResult.Unavailable("preparation_failed")
            if (context.stillAuthorized()) LiveContextResult.Ready(context) else LiveContextResult.Unavailable("expired_or_revoked")
        }
        if (result == null) prepared.cancel()
        return result ?: LiveContextResult.Unavailable("preparation_timeout")
    }
}

/** What one frame says: who the voice is, what the chat was about, and the latest turns. */
internal data class LiveContent(val meta: LiveMeta, val handoff: LiveHandoff, val seedFollows: Boolean = false) {
    /** Over exactly the text the adapter will see, so the host and adapter logs can be matched without logging it. */
    fun digestInput(): String = listOfNotNull(meta.agentName, meta.persona, handoff.summary, handoff.evidence).joinToString("\n")
}

internal class LiveContext(
    private val request: LiveContextRequest,
    private val revision: String,
    /** What the call is told: who the voice is and what the chat was about. A contract backend is told it in `session.open`. */
    val content: LiveContent,
    private val mayRelease: () -> Boolean,
    private val authorized: () -> Boolean = mayRelease,
    val hasChatSnapshot: Boolean = true,
) {
    val binding = "${request.call.value}:${request.agent.value}:${request.conversation.value}:$revision"

    /** Whether the chat excerpt may still go out: authorized, and read no longer ago than a call takes to connect. */
    fun canRelease(): Boolean = mayRelease()

    /** Whether the call may still be told who it is, which does not go stale with the chat. */
    fun stillAuthorized(): Boolean = authorized()
    val hasIdentity: Boolean get() = content.meta.hasIdentity

    /** [withChat] false leaves out the summary and excerpt, as for a call that took too long to connect. */
    fun frame(withChat: Boolean = true) = buildJsonObject {
        put("type", "baken.live_context.v1")
        put("call", request.call.value)
        put("agent", request.agent.value)
        put("conversation", request.conversation.value)
        put("revision", revision)
        content.meta.agentName?.let { put("agent_name", it) }
        content.meta.persona?.let { put("persona", it) }
        if (withChat) content.handoff.summary?.let { put("summary", it) }
        if (withChat) content.handoff.evidence?.let { put("evidence", it) }
        if (content.seedFollows) put("seed_follows", true)
    }.toString()

    /** Reports [stage] of this context, with how long the preparation itself took when it is the `prepared` one. */
    fun observe(stage: String, prepareMs: Long? = null) = Telemetry.event(
        "VoiceLiveRoutes", "live.context.$stage", "callId" attr request.call.value, "revision" attr revision,
        "digest" attr digest(content.digestInput()), "tokens" attr content.handoff.tokens.count,
        "named" attr (content.meta.agentName != null), "summary" attr (content.handoff.summary != null),
        "prepareMs" attr prepareMs,
    )
}

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    .joinToString("") { "%02x".format(it) }


/**
 * What a call may read. [chat] is false when the peer may address the agent but not read the selected conversation:
 * the voice still learns who it is, and nothing else.
 */
internal class LiveContextRequest(
    val call: VoiceCallId,
    val agent: AgentId,
    val conversation: ConversationId,
    val chat: Boolean = true,
) {
    fun mayRead(context: AdminRpcRequestContext): Boolean =
        context.authenticated && context.authorizedAgentIds?.contains(agent.value) != false &&
            (!chat || (context.canAccessConversation(conversation.value) &&
                IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.CHAT_READ)))

    fun hasWireIds(): Boolean = listOf(call.value, agent.value, conversation.value).all(idPattern::matches)
}


internal fun interface LiveTranscriptReader {
    suspend fun read(mayRead: () -> Boolean): JsonArray?
}

/** Indices of the turns a model judged essential and that therefore stay verbatim even when old; null: no judgment. */
internal fun interface LiveEvidenceSelection {
    suspend fun select(spans: List<TranscriptSpan>, mayRead: () -> Boolean): TurnSet?
}

/**
 * What one preparation reads: the chat, who the voice is, and the optional judgment of which old turns to keep. [voiceWords]
 * says whether the note of an earlier call may tell what the voice said on it.
 */
internal class LiveSources(
    val rows: LiveTranscriptReader,
    val meta: LiveMetaReader = LiveMetaReader.None,
    val selection: LiveEvidenceSelection = LiveEvidenceSelection { _, _ -> null },
    val voiceWords: Boolean = false,
)

/** Prepares the handoff while its connection still owns the selected conversation. */
internal class LiveContextPreparation(
    private val request: LiveContextRequest,
    private val isAuthorized: () -> Boolean,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val budget: HandoffBudget = HandoffBudget.DEFAULT,
    /** The handoff's budget once the voice's identity is known: a contract plugin's shrinks by the persona actually sent. */
    private val callAuthorized: () -> Boolean = isAuthorized,
    private val budgetFor: (LiveMeta) -> HandoffBudget = { budget },
) {
    suspend fun prepare(sources: LiveSources, seedFollows: Boolean = false): LiveContext? {
        if (!request.hasWireIds() || !isAuthorized()) return null
        val started = clock.markNow()
        val within = { limitMs: Long -> isAuthorized() && started.elapsedNow().inWholeMilliseconds < limitMs }
        return try {
            withTimeoutOrNull(PREPARE_MS) {
                readHandoff(sources, seedFollows, started) { within(RELEASE_MS) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    /** Convenience for a caller with only a transcript reader. */
    suspend fun prepare(rows: LiveTranscriptReader): LiveContext? = prepare(LiveSources(rows))

    private suspend fun readHandoff(
        sources: LiveSources,
        seedFollows: Boolean,
        started: TimeMark,
        mayRelease: () -> Boolean,
    ): LiveContext? =
        coroutineScope {
            val mayRead = started.mayRead()
            val meta = async { runCatchingMeta(sources.meta, mayRead) }
            val snapshot = if (request.chat) readSnapshot(sources.rows, mayRead) else EMPTY
            val identity = meta.await()
            if (!mayRead()) return@coroutineScope null
            // A chat that cannot be read costs the excerpt and never the identity.
            val (chat, handoff) = handoffOf(snapshot, identity, sources, started)
            if (!mayRead() || hasNothingToSay(handoff, identity)) return@coroutineScope null
            val content = LiveContent(identity, handoff, seedFollows)
            LiveContext(
                request, digest(chat?.toString().orEmpty()), content, mayRelease, callAuthorized,
                hasChatSnapshot = request.chat && snapshot != null,
            )
        }

    private fun hasNothingToSay(handoff: LiveHandoff, identity: LiveMeta) = handoff.isEmpty && !identity.hasIdentity

    /**
     * The handoff, with the rows it was made from. The chat is read again once it is composed: when a message arrived
     * meanwhile, the newer rows are used instead, without asking the selector again (its judgment was about the older turns).
     * Optional work must leave time to return the authorized initial snapshot before the preparation deadline.
     */
    private suspend fun handoffOf(
        snapshot: JsonArray?,
        identity: LiveMeta,
        sources: LiveSources,
        started: TimeMark,
    ): Pair<JsonArray?, LiveHandoff> {
        val mayRead = started.mayRead()
        val nothing = snapshot to LiveHandoff(null, null)
        val transcript = snapshot?.let { parseTranscript(it, sources.voiceWords) } ?: return nothing
        val pinned = selectTurns(transcript, sources.selection, started)
        val composed = compose(transcript, identity, pinned ?: TurnSet.NONE)
        if (!request.chat) return snapshot to composed
        if (!mayRead()) return nothing
        val refresh = minOf(started.optionalMs(), REFRESH_MS)
        // A skipped/timed-out refresh is different from a completed read that returned no authorized rows.
        val latest = withTimeoutOrNull(refresh) { Result.success(readSnapshot(sources.rows, mayRead)) }
        val rows = if (latest == null) snapshot else latest.getOrNull()
        return when (rows) {
            null -> nothing
            snapshot -> snapshot to composed
            else -> parseTranscript(rows, sources.voiceWords)?.let { rows to compose(it, identity, TurnSet.NONE) } ?: nothing
        }
    }

    private suspend fun selectTurns(transcript: LiveTranscript, selection: LiveEvidenceSelection, started: TimeMark): TurnSet? {
        if (transcript.spans.isEmpty()) return null
        return withTimeoutOrNull(started.optionalMs()) { selection.select(transcript.spans, started.mayRead()) }
    }

    private fun TimeMark.mayRead(): () -> Boolean = { isAuthorized() && elapsedNow().inWholeMilliseconds < READ_MS }

    /** What is left for work the handoff can do without. */
    private fun TimeMark.optionalMs(): Long = PREPARE_MS - elapsedNow().inWholeMilliseconds - FINALIZE_MS

    private fun compose(transcript: LiveTranscript, identity: LiveMeta, pinned: TurnSet): LiveHandoff {
        val title = identity.title?.takeIf { request.chat }?.let(::Title)
        return composeHandoff(transcript, title, budgetFor(identity), pinned)
    }

    private suspend fun runCatchingMeta(reader: LiveMetaReader, mayRead: () -> Boolean): LiveMeta = try {
        if (mayRead()) reader.read(mayRead) else LiveMeta()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        LiveMeta()
    }

    private suspend fun readSnapshot(rows: LiveTranscriptReader, mayRead: () -> Boolean): JsonArray? =
        rows.read(mayRead)?.takeIf { it.size <= LIVE_CONTEXT_ROWS }?.takeIf { mayRead() }

    private companion object {
        val EMPTY = JsonArray(emptyList())

        /** How long after the preparation began the chat may still be read. */
        const val READ_MS = 1_000L
        const val PREPARE_MS = 900L
        const val REFRESH_MS = 150L
        const val FINALIZE_MS = 75L

        /**
         * How long after the preparation began the chat may still go out: longer than a call may take to connect (ten seconds
         * to attach, then ten to open the backend), so a slow connection does not cost the voice the chat. Authorization is
         * asked again when it goes out, however recent the read was.
         */
        const val RELEASE_MS = 30_000L
    }
}
