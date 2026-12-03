package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.AppServerControllerState
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.resolveConversationReadTarget
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import com.letta.mobile.runtime.ConversationId as RuntimeConversationId

/**
 * letta-mobile-qr6mr: keeps the host's App Server connection attached to every conversation a client follows through the
 * feed, so the host records the turns other clients start there.
 *
 * The App Server routes a runtime's frames only to the clients that `runtime_start`ed it. A client that reads a conversation
 * only through `feed.subscribe` never sends one, so without this the host never saw (never journaled, never pushed) a turn
 * that another client (a desktop, a second phone, a2a) ran in it, and no re-read could show it. The host owns the feed, so the
 * host attaches: [follow] runs on every answered `feed.subscribe` and starts the runtime once per App Server generation,
 * off the read path. A reconnect (the controller leaving and re-entering a connected state) is a new generation: every
 * conversation that still has a viewer is attached again on it. The App Server has no cheap detach, so a runtime stays
 * attached after its last follower leaves; only [maxFollowed] are remembered for re-attachment, least recently followed
 * forgotten first, and one no longer viewed is dropped at the next re-attachment. Nothing here scales with the roster.
 */
internal class FollowedRuntimeAttacher(
    private val scope: CoroutineScope,
    private val controller: AppServerController,
    /** Whether a connection still views the conversation under the name it was followed by. */
    private val stillFollowed: (ConversationId) -> Boolean,
    /** The agent the host's journal recorded as owning a conversation, for a read that named none. */
    private val ownerOf: (ConversationId) -> AgentId?,
    private val maxFollowed: Int = MAX_FOLLOWED_RUNTIMES,
) {
    /** One followed runtime: the App Server's `{agent, conversation}` scope. */
    private data class Followed(val agent: AgentId, val conversation: ConversationId)

    private val lock = Any()

    /** Bumped when the App Server connection is lost: an attachment belongs to the generation it was made on. */
    private var generation = 0L
    private var connected = true

    /** Followed runtimes, least recently followed first, each with the name its follower views it by. */
    private val wanted = LinkedHashMap<Followed, ConversationId>()

    /** The generation each runtime's attachment was begun on (in flight or done). */
    private val attempted = HashMap<Followed, Long>()

    /** A connection answered `feed.subscribe` for [viewedAs], naming [agent] (or none). Never blocks on the App Server. */
    fun follow(agent: AgentId?, viewedAs: ConversationId) {
        val target = resolveConversationReadTarget(viewedAs)
        val conversation = target?.first ?: viewedAs
        // The journal's recorded owner wins over the one the read named: a read (chat.read) must not make the host start a
        // runtime under an agent that does not own the conversation. An agent-scoped peer was already refused a mismatch.
        val owner = target?.second ?: ownerOf(conversation) ?: agent
        if (owner == null) {
            Telemetry.event(TAG, "feed_follow.owner_unknown")
            return
        }
        val followed = Followed(owner, conversation)
        val attachOn = synchronized(lock) {
            wanted.remove(followed)
            wanted[followed] = viewedAs
            trimLocked()
            if (!connected || attempted[followed] == generation) return
            attempted[followed] = generation
            generation
        }
        attach(followed, attachOn, why = "followed")
    }

    /**
     * The controller's connection [state] changed: losing the connection ends the generation, and the next
     * [AppServerControllerState.Connected] re-attaches every runtime still followed. An error state (a failed start, say)
     * neither ends nor begins one.
     */
    fun onState(state: AppServerControllerState) {
        val (reattach, attachOn) = synchronized(lock) {
            when {
                state is AppServerControllerState.Disconnected && connected -> {
                    connected = false
                    generation += 1
                    attempted.clear()
                    return
                }
                state !is AppServerControllerState.Connected || connected -> return
                else -> {
                    connected = true
                    wanted.entries.removeAll { !stillFollowed(it.value) }
                    wanted.keys.toList().onEach { attempted[it] = generation } to generation
                }
            }
        }
        Telemetry.event(TAG, "feed_follow.reattach", "runtimes" attr reattach.size)
        reattach.forEach { attach(it, attachOn, why = "reconnected") }
    }

    /** Starts [followed]'s runtime on generation [attachOn], undispatched so an attachment that needs no round trip is immediate. */
    private fun attach(followed: Followed, attachOn: Long, why: String) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable {
                controller.startRuntime(
                    agentId = followed.agent,
                    conversationId = RuntimeConversationId(followed.conversation.value),
                    mode = null,
                    recoverApprovals = false,
                    forceDeviceStatus = false,
                )
            }.onSuccess {
                Telemetry.event(TAG, "feed_follow.attached", "why" attr why)
            }.onFailure { error ->
                // Not attached: the next follow (or reconnect) tries again.
                synchronized(lock) { if (attempted[followed] == attachOn) attempted.remove(followed) }
                Telemetry.event(
                    TAG, "feed_follow.attach_failed", "why" attr why, "error" attr (error.message ?: error.toString()),
                    level = Telemetry.Level.WARN,
                )
            }
        }
    }

    private fun trimLocked() {
        while (wanted.size > maxFollowed) {
            val eldest = wanted.keys.first()
            wanted.remove(eldest)
            attempted.remove(eldest)
        }
    }

    private companion object {
        const val TAG = "IrohNode"

        /** Followed runtimes remembered for re-attachment: eight connections' worth of followed conversations. */
        const val MAX_FOLLOWED_RUNTIMES = DEFAULT_MAX_FOLLOWED_CONVERSATIONS * 8
    }
}
