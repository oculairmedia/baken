package com.letta.mobile.channel

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.core.content.edit
import javax.inject.Inject
import javax.inject.Singleton
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.encodeToString

@Singleton
class ChannelSyncStateStore @Inject constructor(
    @ApplicationContext context: Context,
) : IChannelSyncStateStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getProcessedLastActivityAt(conversationId: String): String? = prefs.getString(processedKey(conversationId), null)

    override fun setProcessedLastActivityAt(conversationId: String, value: String) {
        prefs.edit { putString(processedKey(conversationId), value) }
    }
    override fun getLastNotifiedMessageId(conversationId: String): String? = prefs.getString(notifiedKey(conversationId), null)
    override fun wasNotified(conversationId: String, messageId: String): Boolean =
        getLastNotifiedMessageId(conversationId) == messageId || messageId in recentIds(conversationId)

    override fun setLastNotifiedMessageId(conversationId: String, messageId: String) {
        val recent = (recentIds(conversationId) + messageId).distinct().takeLast(MAX_RECENT_NOTIFICATIONS)
        val encoded = LettaJson.persisted.encodeToString(recent)
        prefs.edit { putString(notifiedKey(conversationId), messageId).putString("recent-notified::$conversationId", encoded) }
    }

    private fun recentIds(conversationId: String): List<String> =
        prefs.getString("recent-notified::$conversationId", null)
            ?.let { runCatching { LettaJson.persisted.decodeFromString<List<String>>(it) }.getOrNull() }.orEmpty()

    private fun recentKey(conversationId: String) = "recent-notified::$conversationId"
    private fun processedKey(conversationId: String) = "processed::$conversationId"
    private fun notifiedKey(conversationId: String) = "notified::$conversationId"
    companion object {
        private const val MAX_RECENT_NOTIFICATIONS = 32
        private const val PREFS_NAME = "channel_sync_state"
    }
}
