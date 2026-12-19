package ca.oculair.baken.testutil

import ca.oculair.baken.data.channel.NotificationDelivery
import ca.oculair.baken.data.channel.NotificationDeliveryCandidate
import ca.oculair.baken.data.channel.NotificationDeliveryDecision

class FakeNotificationDelivery(
    var decision: NotificationDeliveryDecision,
) : NotificationDelivery {
    val submitted: MutableList<NotificationDeliveryCandidate> = mutableListOf()

    override fun submit(candidate: NotificationDeliveryCandidate): NotificationDeliveryDecision {
        submitted += candidate
        return decision
    }
}
