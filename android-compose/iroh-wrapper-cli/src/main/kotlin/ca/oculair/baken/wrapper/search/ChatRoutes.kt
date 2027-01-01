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

internal class IndexHealth {
    @Volatile var available = true
    var waitMillis = 5000L

    fun attempt(action: () -> Unit) {
        try {
            action()
            available = true
            waitMillis = 5000L
        } catch (failure: Throwable) {
            available = false
            waitMillis = minOf(300000L, waitMillis * 2)
            report(failure)
        }
    }
}

private fun report(failure: Throwable) {
    System.err.println("[chat-index] unavailable: ${failure.javaClass.simpleName}")
}

internal fun chatRoutes(scope: CoroutineScope, backend: File): AdminRpcRoutes? = runCatching {
    androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(":memory:").use { db ->
        db.runSql("create virtual table probe using fts5(body)")
    }
    val key = UUID.nameUUIDFromBytes(backend.absolutePath.toByteArray())
    val directory = File(System.getProperty("user.home"), ".baken/search-$key")
    val store = SqlChatStore(directory)
    val health = IndexHealth()
    val worker = Executors.newSingleThreadExecutor { work ->
        Thread(work, "chat-index").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }.asCoroutineDispatcher()
    val supervisor = kotlinx.coroutines.SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job])
    scope.launch(worker + supervisor) {
        while (isActive) {
            runInterruptible {
                health.attempt {
                    store.refreshRecovering(backend.resolve("conversations"))
                }
            }
            delay(health.waitMillis)
        }
    }.invokeOnCompletion { worker.close(); supervisor.complete() }
    routes(store, health)
}.onFailure(::report).getOrNull()

private fun SqlChatStore.refreshRecovering(chats: File) {
    try {
        refresh(chats)
    } catch (failure: androidx.sqlite.SQLiteException) {
        if (failure.message.orEmpty().contains(Regex("(?i)malformed|not a database|SQLITE_CORRUPT"))) discard()
        throw failure
    } catch (failure: UnknownSchema) {
        discard()
        throw failure
    }
}

private fun routes(store: ChatStore, health: IndexHealth) = AdminRpcRoutes { router ->
    router.registerScoped(SEARCH) { params, context ->
        withContext(Dispatchers.IO) {
            check(context.authenticated && health.available)
            store.search(params ?: JsonObject(emptyMap()), context.authorizedAgentIds, context.authorizedConversationIds)
        }
    }
    router.featureCapabilities += SEARCH
}
