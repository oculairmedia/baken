@file:OptIn(ExperimentalUuidApi::class)

package ca.oculair.baken.web.data

import ca.oculair.baken.data.transport.appserver.AppServerTerminalConsumerId
import kotlinx.browser.sessionStorage
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val STORAGE_KEY = "letta.web.terminalConsumerId"
private const val WEB_SURFACE = "letta-web"
private val pageConsumer by pageTerminalConsumer()

/** Every session on this page shares one consumer. Tab storage also preserves it across reloads when available. */
internal fun webTabTerminalConsumerId(): AppServerTerminalConsumerId = pageConsumer

internal fun pageTerminalConsumer(
    read: (String) -> String? = { sessionStorage.getItem(it) },
    write: (String, String) -> Unit = { key, value -> sessionStorage.setItem(key, value) },
    newId: () -> String = { Uuid.random().toString() },
): Lazy<AppServerTerminalConsumerId> = lazy {
    val stored = runCatching { read(STORAGE_KEY) }.getOrNull()?.takeIf(AppServerTerminalConsumerId::isValid)
    if (stored != null) return@lazy AppServerTerminalConsumerId(stored)
    val minted = AppServerTerminalConsumerId.forClient(WEB_SURFACE, newId())
    runCatching { write(STORAGE_KEY, minted.value) }
    minted
}
