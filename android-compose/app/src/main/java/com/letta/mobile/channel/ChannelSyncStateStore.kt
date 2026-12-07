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

    override fun getProcessedLastActivityAt(conversationId: ChannelSyncKey): String? = prefs.getString(processedKey(conversationId), null)

    override fun setProcessedLastActivityAt(conversationId: ChannelSyncKey, value: String) {
        prefs.edit { putString(processedKey(conversationId), value) }
    }
    override fun getLastNotifiedMessageId(conversationId: ChannelSyncKey): String? = prefs.getString(notifiedKey(conversationId), null)
    override fun wasNotified(conversationId: ChannelSyncKey, messageId: String): Boolean =
        getLastNotifiedMessageId(conversationId) == messageId || messageId in recentIds(conversationId)

    override fun setLastNotifiedMessageId(conversationId: ChannelSyncKey, messageId: String) {
        val recent = (recentIds(conversationId) + messageId).distinct().takeLast(MAX_RECENT_NOTIFICATIONS)
        val encoded = LettaJson.persisted.encodeToString(recent)
        prefs.edit { putString(notifiedKey(conversationId), messageId).putString(recentKey(conversationId), encoded) }
    }

    private fun recentIds(conversationId: ChannelSyncKey): List<String> =
        prefs.getString(recentKey(conversationId), null)
            ?.let { runCatching { LettaJson.persisted.decodeFromString<List<String>>(it) }.getOrNull() }.orEmpty()

    private fun recentKey(conversationId: ChannelSyncKey) = "recent-notified::${conversationId.value}"
    private fun processedKey(conversationId: ChannelSyncKey) = "processed::${conversationId.value}"
    private fun notifiedKey(conversationId: ChannelSyncKey) = "notified::${conversationId.value}"
    companion object {
        private const val MAX_RECENT_NOTIFICATIONS = 32
        private const val PREFS_NAME = "channel_sync_state"
    }
}
