package ca.oculair.baken.ui.chat.render.appcontext

import ca.oculair.baken.ui.chat.render.withAppContext

/** The marked [context] of an open app for one send; [accepted] runs once a message really took it along. */
class AppContextSend(private val context: String, private val accepted: () -> Unit) {
    /** What goes out for the [typed] text. */
    fun wire(typed: String): String = withAppContext(typed, context)

    /** The message with the [typed] text went out. */
    fun sent(typed: String) {
        if (context.isEmpty() || wire(typed) != typed) accepted()
    }

    companion object {
        /** A send without an open app. */
        val None = AppContextSend("") {}
    }
}
