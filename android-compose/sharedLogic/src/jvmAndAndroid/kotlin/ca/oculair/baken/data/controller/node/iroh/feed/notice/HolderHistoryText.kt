package ca.oculair.baken.data.controller.node.iroh.feed.notice

import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

internal class HolderHistoryText(locale: Locale = Locale.getDefault()) {
    private val bundle = ResourceBundle.getBundle("HolderHistory", locale)

    fun text(key: String, vararg args: String): String = MessageFormat.format(bundle.getString(key), *args)
}
