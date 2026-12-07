package com.letta.mobile.channel

interface IChannelSyncStateStore {
    fun getProcessedLastActivityAt(conversationId: ChannelSyncKey): String?
    fun setProcessedLastActivityAt(conversationId: ChannelSyncKey, value: String)
    fun wasNotified(conversationId: ChannelSyncKey, messageId: String): Boolean =
        getLastNotifiedMessageId(conversationId) == messageId
    fun getLastNotifiedMessageId(conversationId: ChannelSyncKey): String?
    fun setLastNotifiedMessageId(conversationId: ChannelSyncKey, messageId: String)
}

@JvmInline
value class ChannelSyncKey(val value: String)
