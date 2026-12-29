package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.ui.chat.render.withAppContext

/** The marked [context] of an open app for one send; [accepted] runs once a message really took it along. */
internal class AppContextSend(private val context: String, private val accepted: () -> Unit) {
    fun wire(typed: String): String = withAppContext(typed, context)

    fun sent(typed: String) {
        if (context.isEmpty() || wire(typed) != typed) accepted()
    }

    companion object {
        val None = AppContextSend("") {}
    }
}
