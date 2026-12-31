package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.runtime.ConversationRowsSource
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerRequestFailedException
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The turn identity ledger's rows source: `conversationMessagesList`, newest first. Pages walk
 * back with the `before` cursor.
 *
 * The App Server drops (never answers) a reply over its 4 MiB wire budget (letta.js
 * `WIRE_LIMITS.SCOPE_BYTES`), and closes the whole connection when a reply under it overflows the
 * connection's outbound queue; a few rows carrying inline screenshots reach both. So pages are
 * small, each waits [pageTimeout] rather than the client's request timeout, an unanswered window
 * is retried at half its size (an answered one lets the next grow back), and the walk ends within
 * [budget] with the rows it has: a row too
 * large to be served alone, and everything older, stays unidentified, which the ledger allows.
 * The ledger's caller (`message.list`) waits on this walk, so it must never hold it for long.
 */
internal class AppServerConversationRows(
    private val client: AppServerClient,
    private val pageTimeout: Duration = PAGE_TIMEOUT,
    private val budget: Duration = WALK_BUDGET,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : ConversationRowsSource {
    override suspend fun newestRows(conversationId: String, limit: Int): List<JsonObject> {
        val started = timeSource.markNow()
        val collected = ArrayList<JsonObject>()
        var before: String? = null
        var pageSize = PAGE_LIMIT
        var ended = limit <= 0
        while (!ended && started.elapsedNow() < budget) {
            val size = minOf(pageSize, limit - collected.size)
            val page = page(conversationId, size, before)
            if (page == null) {
                // Unanswered: halve the window, or end at a row too large to serve alone.
                ended = size == 1
                pageSize = maxOf(1, size / 2)
            } else {
                // Rows message.list would not serve (synthetic skill envelopes) never open a turn for a client.
                collected += page.filter { MessageListWireProjection.projectMessage(it, conversationId) != null }
                before = cursorOf(page)
                ended = isLastPage(page, size) || collected.size >= limit
                pageSize = minOf(PAGE_LIMIT, size * 2)
            }
        }
        return collected
    }

    private fun isLastPage(page: List<JsonObject>, size: Int): Boolean = page.size < size || cursorOf(page) == null

    private fun cursorOf(page: List<JsonObject>): String? = page.lastOrNull()?.get("id")?.jsonPrimitive?.contentOrNull

    /** One window, or null when the App Server did not answer in time (an oversized reply is dropped). */
    private suspend fun page(conversationId: String, size: Int, before: String?): List<JsonObject>? {
        // Shorter than the client's own request timeout, so an unanswered window ends here.
        val response = try {
            withTimeoutOrNull(pageTimeout) {
                client.conversationMessagesList(
                    AppServerCommand.ConversationMessagesList(
                        requestId = NativeAdmin.requestId(),
                        conversationId = conversationId,
                        query = NativeAdmin.queryOf(
                            "limit" to size.toString(), "order" to "desc", "before" to before, IMAGE_LIMIT_QUERY,
                        ),
                    ),
                )
            } ?: return null
        } catch (failed: AppServerRequestFailedException) {
            // A reply that overflows the App Server's outbound queue closes the whole connection; another
            // attempt would close it again, so the walk ends with the newer rows (an empty page ends it).
            Telemetry.event("TurnIdentity", "rows.walkEnded", "conversationId" attr conversationId, "error" attr failed.toString())
            return emptyList()
        }
        if (!response.success) return emptyList()
        return (response.messages as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    }

    private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this?.toList() ?: emptyList()

    internal companion object {
        const val PAGE_LIMIT = 20
        val PAGE_TIMEOUT = 3.seconds
        val WALK_BUDGET = 15.seconds
    }
}

/**
 * A [ConversationRowsSource] whose App Server client arrives after the ledger is built: the Iroh
 * endpoint (and so the ledger) exists before the controller and its native client do.
 */
class LateBoundConversationRows : ConversationRowsSource {
    private val delegate = AtomicReference<ConversationRowsSource?>(null)

    fun bind(client: AppServerClient) {
        delegate.set(AppServerConversationRows(client))
    }

    override suspend fun newestRows(conversationId: String, limit: Int): List<JsonObject> =
        delegate.get()?.newestRows(conversationId, limit).orEmpty()
}
