package com.letta.mobile.testutil

import com.letta.mobile.channel.ChannelSyncKey
import com.letta.mobile.channel.IChannelSyncStateStore

class FakeChannelSyncStateStore(
    initialProcessed: Map<String, String> = emptyMap(),
    initialNotified: Map<String, String> = emptyMap(),
) : IChannelSyncStateStore {
    val processed: MutableMap<String, String> = initialProcessed.toMutableMap()
    val notified: MutableMap<String, String> = initialNotified.toMutableMap()

    override fun getProcessedLastActivityAt(conversationId: ChannelSyncKey): String? = processed[conversationId.value]

    override fun setProcessedLastActivityAt(conversationId: ChannelSyncKey, value: String) {
        processed[conversationId.value] = value
    }

    override fun getLastNotifiedMessageId(conversationId: ChannelSyncKey): String? = notified[conversationId.value]

    override fun setLastNotifiedMessageId(conversationId: ChannelSyncKey, messageId: String) {
        notified[conversationId.value] = messageId
    }
}
