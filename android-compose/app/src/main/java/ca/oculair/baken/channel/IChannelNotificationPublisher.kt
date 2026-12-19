package ca.oculair.baken.channel

interface IChannelNotificationPublisher {
    fun publish(notification: ChannelNotification): Boolean
}
