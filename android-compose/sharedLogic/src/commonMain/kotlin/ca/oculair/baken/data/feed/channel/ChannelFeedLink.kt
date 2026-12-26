@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ca.oculair.baken.data.feed.channel

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.timeline.TimelineRemotePageException
import ca.oculair.baken.data.timeline.presentation.FeedRouteGeneration
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import ca.oculair.baken.data.feed.client.FeedLink
import ca.oculair.baken.data.feed.client.FeedReply
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The feed link over a session's channel transport: one `admin_rpc` per read, and the host's `feed_delta` pushes. */
private fun channelFeedLink(transport: IChannelTransport): FeedLink = ChannelFeedLink(transport)

/** Carries the backend session across presentations without retaining the underlying channel in the cache. */
fun sessionFeedTransport(
    transport: IChannelTransport,
    session: ca.oculair.baken.data.presence.ActiveTurnSession?,
): IChannelTransport = SessionFeedTransport(transport, session?.heldFeeds)

private class SessionFeedTransport(
    val channel: IChannelTransport,
    val feeds: ca.oculair.baken.data.feed.client.HeldFeeds?,
) : IChannelTransport by channel

private class ChannelFeedLink(
    private val transport: IChannelTransport,
    override val feeds: ca.oculair.baken.data.feed.client.HeldFeeds? = null,
    override val backend: String? = transport.hostNodeId,
) : FeedLink, ca.oculair.baken.data.feed.client.FeedBackend {
    override val hostCapabilities: Set<String> get() = transport.hostCapabilities

    override val connection: Flow<String?> = flow {
        emitAll(
            transport.state.map { state ->
                (state as? ChannelTransportState.Connected)?.let { "${it.sessionId}#${it.connectionEpoch}" }
            },
        )
    }

    override val pushes: Flow<JsonObject> = flow {
        emitAll(
            transport.events.mapNotNull { frame ->
                (frame as? ServerFrame.Unknown)?.takeIf { it.type == ConversationFeedWire.FRAME_TYPE }?.raw
            },
        )
    }

    override suspend fun call(method: String, params: JsonObject): FeedReply =
        transport.adminRpc(method = method, path = "", body = params.toString())
            .let { FeedReply(success = it.success, result = it.result, error = it.error) }
}

/**
 * The feed of [conversation] over [transport], or null when its host does not serve and push the feed: the caller then keeps
 * the path it had. [conversation] is the id the client views the conversation by. The conversation's running turns are reported
 * to [transport]'s turn owner, so a client attaching mid-turn shows the turn and can stop it.
 */
private fun channelFeedTimelineSource(
    transport: IChannelTransport,
    agent: ca.oculair.baken.data.model.AgentId,
    conversation: ca.oculair.baken.data.model.ConversationId,
    scope: kotlinx.coroutines.CoroutineScope,
    sink: suspend (ca.oculair.baken.data.model.LettaMessage) -> Unit = {},
): ca.oculair.baken.data.feed.client.FeedTimelineSource? {
    val link = channelFeedLink(transport)
    return ca.oculair.baken.data.feed.client.FeedTimelineSource(
        link, agent, conversation, scope, transport.activeTurnEvents, sink,
    )
        .takeIf { ca.oculair.baken.data.feed.client.FeedTimelineSource.isAvailable(link) }
}

/**
 * The rows a chat presentation draws for [conversation] when [transport]'s host serves and pushes the feed, or null when it
 * does not (the presentation then reads the ledger, unchanged). The source is built and started in the scope it is given
 * (the presentation's own), so it stops when the presentation closes, and a conversation switch rebinds by opening a new one.
 * It reports the conversation's running turns to [transport]'s turn owner.
 */
fun channelFeedRows(
    transport: IChannelTransport,
    agent: ca.oculair.baken.data.model.AgentId,
    conversation: ca.oculair.baken.data.model.ConversationId,
): ca.oculair.baken.data.feed.client.FeedRowsFactory? = routedFeedRows(transport, agent, conversation)

private fun routedFeedRows(
    transport: IChannelTransport,
    agent: ca.oculair.baken.data.model.AgentId,
    conversation: ca.oculair.baken.data.model.ConversationId,
): ca.oculair.baken.data.feed.client.FeedRowsFactory? {
    val session = transport as? SessionFeedTransport
    val primary = fixedFeedRows(transport, agent, conversation, session?.feeds) ?: return null
    val route = transport.activeTurnEvents as? AttachedFeeds ?: return primary
    return { scope ->
        val presented = MutableStateFlow<List<ca.oculair.baken.data.chat.projection.ChatRenderItem>?>(null)
        scope.launch {
            route.feedTransport(agent to conversation).distinctUntilChanged().flatMapLatest { selected ->
                flow {
                    val generation = FeedRouteGeneration()
                    val holder = selected.takeUnless { it === (session?.channel ?: transport) }?.let(::archiveReader)
                    emit(RoutedFeedRows<ChatRenderItem>(generation, holder, null))
                    coroutineScope {
                        val factory = selected.state.mapNotNull { fixedFeedRows(selected, agent, conversation, session?.feeds) }.first()
                        emitAll(factory(this).filterNotNull().map { rows ->
                            val window = rows as? RoutedFeedRows<ChatRenderItem>
                            if (window == null) RoutedFeedRows(generation, holder, rows)
                            else RoutedFeedRows(window.generation, holder, window.readyRows)
                        })
                    }
                }
            }.buffer(0).collect { presented.value = it }
        }
        presented.asStateFlow()
    }
}

private fun fixedFeedRows(
    transport: IChannelTransport,
    agent: ca.oculair.baken.data.model.AgentId,
    conversation: ca.oculair.baken.data.model.ConversationId,
    feeds: ca.oculair.baken.data.feed.client.HeldFeeds?,
) = ca.oculair.baken.data.feed.client.FeedTimelineSource.rowsFor(
    ChannelFeedLink(transport, feeds), agent, conversation, transport.activeTurnEvents,
)

/** [channelFeedRows] for the conversation a ledger [scope] names, over [transport] when there is one; null keeps the ledger. */
fun channelFeedRows(
    transport: IChannelTransport?,
    scope: ca.oculair.baken.data.timeline.snapshot.TimelineScope,
): ca.oculair.baken.data.feed.client.FeedRowsFactory? {
    val agent = scope.agentId ?: return null
    transport ?: return null
    return routedFeedRows(
        transport, ca.oculair.baken.data.model.AgentId(agent), ca.oculair.baken.data.model.ConversationId(scope.conversationId),
    )
}

internal fun archiveReader(transport: IChannelTransport): suspend (String) -> JsonElement? = { path ->
    val reply = runCatchingCancellable {
        transport.adminRpc(method = "message.list", path = path, body = null)
    }.getOrElse { failure ->
        throw TimelineRemotePageException.Transport("Holder message.list failed", failure)
    }
    if (!reply.success) throw TimelineRemotePageException.Transport("Holder message.list failed")
    reply.result
}
