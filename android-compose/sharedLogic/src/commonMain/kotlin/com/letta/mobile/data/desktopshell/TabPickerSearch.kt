package com.letta.mobile.data.desktopshell

import com.letta.mobile.data.chat.selection.isConversationMessageTarget

/** One thing the tab strip's picker can open in a tab: a conversation or a canvas. */
data class TabPickerItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val kind: Kind,
    /** Conversation tags retained even in the legacy tab-picker projection. */
    val tags: List<String> = emptyList(),
) {
    enum class Kind { CONVERSATION, CANVAS }
}

/**
 * Filters the picker's items by a typed query: every whitespace-separated word must appear in the
 * title or subtitle, case-insensitively, so "canvas mer" finds "Canvas (Meridian)". A blank query
 * keeps every item in its given order (recency, as the host supplies them).
 */
object TabPickerSearch {
    fun filter(items: List<TabPickerItem>, query: String): List<TabPickerItem> {
        val targets = items.filter { it.kind != TabPickerItem.Kind.CONVERSATION || it.tags.isConversationMessageTarget() }
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return targets
        return targets.filter { item ->
            val haystack = "${item.title} ${item.subtitle}".lowercase()
            words.all { word -> haystack.contains(word.lowercase()) }
        }
    }
}
