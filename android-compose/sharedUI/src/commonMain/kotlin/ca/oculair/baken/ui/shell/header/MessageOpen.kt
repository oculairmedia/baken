package ca.oculair.baken.ui.shell.header

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
internal class MessageOpen(val chat: String, val identity: String, val valid: () -> Boolean)

internal class SearchWindow {
    var request by mutableStateOf<MessageOpen?>(null)

    fun expireInvalid() {
        if (request?.valid?.invoke() == false) request = null
    }

    suspend fun consume(chat: String, navigate: suspend (String) -> Boolean): String? {
        expireInvalid()
        val pending = request?.takeIf { it.chat == chat } ?: return null
        request = null
        return pending.identity.takeUnless { navigate(it) }
    }

    fun failed() { request = null }
}
