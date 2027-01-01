package ca.oculair.baken.wrapper.search

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private const val SEARCH = "chat.search"

internal fun chatRoutes(scope: CoroutineScope, backend: File): AdminRpcRoutes {
    val key = UUID.nameUUIDFromBytes(backend.absolutePath.toByteArray())
    val directory = File(System.getProperty("user.home"), ".baken/search-$key")
    val store = SqlChatStore(directory)
    val worker = Executors.newSingleThreadExecutor { work ->
        Thread(work, "chat-index").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }.asCoroutineDispatcher()
    scope.launch(worker) {
        while (isActive) {
            try {
                runInterruptible { store.refresh(backend.resolve("conversations")) }
            } catch (_: androidx.sqlite.SQLiteException) {
                store.discard()
            } catch (_: IllegalStateException) {
                store.discard()
            } catch (_: java.io.IOException) {
                // A transcript may disappear while being read. Reconcile on the next pass.
            }
            delay(5000)
        }
    }.invokeOnCompletion { worker.close() }
    return routes(store)
}

private fun routes(store: ChatStore) = AdminRpcRoutes { router ->
    router.registerScoped(SEARCH) { params, context ->
        withContext(Dispatchers.IO) {
            check(context.authenticated)
            store.search(params ?: JsonObject(emptyMap()), context.authorizedAgentIds, context.authorizedConversationIds)
        }
    }
    router.featureCapabilities += SEARCH
}
