package com.letta.mobile.ui.navigation

import com.letta.mobile.data.model.ConversationId

internal object AppTestTags {
    const val SCREEN_CONVERSATIONS = "screen.conversations"
    const val CONVERSATIONS_SEARCH = "conversations.search"
    const val CONVERSATIONS_FIRST_RUN_WELCOME = "conversations.first-run-welcome"
    const val SCREEN_SETTINGS = "screen.settings"
    const val SETTINGS_SERVER_CONFIGURATION = "settings.server-configuration"
    const val SETTINGS_API_TOKEN = "settings.api-token"
    const val SCREEN_AGENTS = "screen.agents"
    const val AGENTS_CREATE = "agents.create"
    const val SCREEN_ADMIN = "screen.admin"
    const val ADMIN_MENU = "admin.menu"
    const val ADMIN_AGENTS = "admin.drawer.agents"

    fun conversationRow(id: ConversationId): String = "conversation.row:${id.value}"
}
