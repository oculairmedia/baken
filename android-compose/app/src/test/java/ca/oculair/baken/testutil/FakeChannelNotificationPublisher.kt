package ca.oculair.baken.testutil

import ca.oculair.baken.channel.ChannelNotification
import ca.oculair.baken.channel.IChannelNotificationPublisher

class FakeChannelNotificationPublisher(
    var accepted: Boolean = true,
) : IChannelNotificationPublisher {
    val published: MutableList<ChannelNotification> = mutableListOf()

    override fun publish(notification: ChannelNotification): Boolean {
        published += notification
        return accepted
    }
}
