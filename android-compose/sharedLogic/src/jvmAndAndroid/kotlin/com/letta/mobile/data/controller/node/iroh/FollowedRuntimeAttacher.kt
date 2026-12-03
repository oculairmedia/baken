package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.AppServerControllerState
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.IdFormats
import com.letta.mobile.data.model.resolveConversationReadTarget
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.letta.mobile.runtime.ConversationId as RuntimeConversationId

/**
 * Keeps the host's App Server connection attached to every conversation a client follows through the
 * feed, so the host records the turns other clients start there.
 *
 * The App Server routes a runtime's frames only to the clients that `runtime_start`ed it. A client that reads a conversation
 * only through `feed.subscribe` never sends one, so without this the host never saw (never journaled, never pushed) a turn
 * that another client (a desktop, a second phone, a2a) ran in it, and no re-read could show it. The host owns the feed, so the
 * host attaches: [follow] runs on every answered `feed.subscribe` and starts the runtime once per App Server generation,
 * off the read path. A reconnect (the controller leaving and re-entering a connected state) is a new generation: every
 * conversation that still has a viewer is attached again on it. The App Server has no cheap detach, so a runtime stays
 * attached after its last follower leaves; only [maxFollowed] are remembered for re-attachment, least recently followed
 * forgotten first, and one none of whose names is viewed any more is dropped at the next re-attachment. Nothing here
 * scales with the roster.
 *
 * A read needs only `chat.read`, while starting a runtime is a send-tier action, so the runtime is started under the
 * conversation's owner by the host's own records ([recordedOwner]: the journal, then the App Server), never under the agent
 * the read named. A start the App Server refuses is not retried on that generation for [retryBackoffMs].
 */
internal class FollowedRuntimeAttacher(
    private val scope: CoroutineScope,
    private val controller: AppServerController,
    /** Whether a connection still views the conversation under the name it was followed by. */
    private val stillFollowed: (ConversationId) -> Boolean,
    /**
     * The agent that owns a conversation by the host's records (the journal, then the App Server's `conversation_retrieve`),
     * or null when neither can say. It may read disk and make a round trip; it runs in the launched coroutine, never inline.
     */
    private val recordedOwner: suspend (ConversationId) -> AgentId?,
    private val maxFollowed: Int = MAX_FOLLOWED_RUNTIMES,
    private val retryBackoffMs: Long = FAILED_START_BACKOFF_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** Bumped when the App Server connection is lost: an attachment belongs to the generation it was made on. */
    private var generation = 0L
    private var connected = true

    /**
     * Followed runtimes (the App Server's `{agent, conversation}` scope), least recently followed first, each with every name
     * its followers view it by (`conv-default-<agent>` and the bare `default` are two names for one runtime), the name last
     * followed last and at most [MAX_NAMES_PER_RUNTIME] kept.
     */
    private val wanted = LinkedHashMap<Followed, LinkedHashSet<ConversationId>>()

    /** The generation each runtime's attachment was begun on (in flight or done). */
    private val attempted = HashMap<Followed, Long>()

    /** When a runtime whose start failed on this generation may be tried again (wall clock, ms). */
    private val retryAfter = HashMap<Followed, Long>()

    /**
     * A connection answered `feed.subscribe` for [viewedAs], naming [agent] (or none). Returns at once: the owner is resolved
     * and the runtime started in a launched coroutine.
     */
    fun follow(agent: AgentId?, viewedAs: ConversationId) {
        scope.launch {
            val followed = resolve(agent, viewedAs) ?: return@launch
            val attachOn = synchronized(lock) {
                val names = wanted.remove(followed) ?: LinkedHashSet()
                names.remove(viewedAs)
                names.add(viewedAs)
                while (names.size > MAX_NAMES_PER_RUNTIME) names.remove(names.first())
                wanted[followed] = names
                trimLocked()
                claimLocked(followed)
            } ?: return@launch
            start(followed, attachOn, why = "followed")
        }
    }

    /**
     * The controller's connection [state] changed: losing the connection ends the generation, and the next
     * [AppServerControllerState.Connected] re-attaches every runtime still followed. An error state (a failed start, say)
     * neither ends nor begins one.
     */
    fun onState(state: AppServerControllerState) {
        val claimed = synchronized(lock) {
            when {
                state is AppServerControllerState.Disconnected && connected -> {
                    connected = false
                    generation += 1
                    attempted.clear()
                    retryAfter.clear()
                    return
                }
                state !is AppServerControllerState.Connected || connected -> return
                else -> {
                    connected = true
                    // A runtime is kept while any of its names is still followed: only the names nobody views any
                    // more are pruned, and the runtime is dropped once none remain.
                    wanted.entries.removeAll { entry ->
                        entry.value.removeAll { !stillFollowed(it) }
                        entry.value.isEmpty()
                    }
                    wanted.keys.mapNotNull { followed -> claimLocked(followed)?.let { followed to it } }
                }
            }
        }
        Telemetry.event(TAG, "feed_follow.reattach", "runtimes" attr claimed.size)
        claimed.forEach { (followed, attachOn) -> scope.launch { start(followed, attachOn, why = "reconnected") } }
    }

    /**
     * The runtime [viewedAs] is attached under: a `conv-default-<agent>` alias names its owner, the bare `default` belongs to
     * the agent the read named (it is that agent's own default conversation), any other conversation to its recorded owner.
     */
    private suspend fun resolve(agent: AgentId?, viewedAs: ConversationId): Followed? {
        val target = resolveConversationReadTarget(viewedAs)
        val conversation = target?.first ?: viewedAs
        val owner = target?.second
            ?: agent?.takeIf { conversation.value == IdFormats.DEFAULT_CONVERSATION_ID }
            ?: runCatchingCancellable { recordedOwner(conversation) }.getOrNull()
                .takeUnless { conversation.value == IdFormats.DEFAULT_CONVERSATION_ID }
        if (owner == null) {
            Telemetry.event(TAG, "feed_follow.owner_unknown")
            return null
        }
        if (agent != null && agent != owner) Telemetry.event(TAG, "feed_follow.named_agent_not_owner")
        return owner to conversation
    }

    /**
     * Claims [followed]'s attachment on the current generation, or null when it must not start now: disconnected, already
     * begun on this generation, or backing off a failed start. Both [follow] and [onState] claim here, under [lock], so one
     * runtime is started at most once per generation.
     */
    private fun claimLocked(followed: Followed): Long? {
        if (!connected || attempted[followed] == generation) return null
        if (nowMs() < (retryAfter[followed] ?: Long.MIN_VALUE)) return null
        attempted[followed] = generation
        return generation
    }

    /** Starts [followed]'s runtime, claimed on generation [attachOn]. */
    private suspend fun start(followed: Followed, attachOn: Long, why: String) {
        runCatchingCancellable {
            controller.startRuntime(
                agentId = followed.first,
                conversationId = RuntimeConversationId(followed.second.value),
                mode = null,
                recoverApprovals = false,
                forceDeviceStatus = false,
            )
        }.onSuccess {
            Telemetry.event(TAG, "feed_follow.attached", "why" attr why)
        }.onFailure { error ->
            // Not attached: a later follow (or the next reconnect) tries again, but not before the backoff.
            synchronized(lock) {
                if (attempted[followed] == attachOn) {
                    attempted.remove(followed)
                    retryAfter[followed] = nowMs() + retryBackoffMs
                }
            }
            Telemetry.event(
                TAG, "feed_follow.attach_failed", "why" attr why, "error" attr (error.message ?: error.toString()),
                level = Telemetry.Level.WARN,
            )
        }
    }

    private fun trimLocked() {
        while (wanted.size > maxFollowed) {
            val eldest = wanted.keys.first()
            wanted.remove(eldest)
            attempted.remove(eldest)
            retryAfter.remove(eldest)
        }
    }
}

/** One followed runtime: the App Server's `{agent, conversation}` scope. */
private typealias Followed = Pair<AgentId, ConversationId>

private const val TAG = "IrohNode"

/** Followed runtimes remembered for re-attachment: eight connections' worth of followed conversations. */
private const val MAX_FOLLOWED_RUNTIMES = DEFAULT_MAX_FOLLOWED_CONVERSATIONS * 8

/** Viewing names remembered per followed runtime (`conv-default-<agent>` and the bare `default` are two of them). */
private const val MAX_NAMES_PER_RUNTIME = 8

/** How long a runtime whose start was refused waits before a follow may try it again on the same generation. */
private const val FAILED_START_BACKOFF_MS = 60_000L
