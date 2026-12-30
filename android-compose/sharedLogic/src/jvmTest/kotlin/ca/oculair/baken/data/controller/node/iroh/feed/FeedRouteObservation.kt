package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.feed.wire.ConversationFeedWire

/** Lets the test pause a response after the snapshot cursor has been captured. */
internal fun AdminRpcRouter.observeFeedResponse(completed: suspend () -> Unit) {
    val method = ConversationFeedWire.SUBSCRIBE
    val handler = checkNotNull(handlers[method])
    registerScoped(method) { params, context -> handler(params, context).also { completed() } }
}
