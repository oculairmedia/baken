package com.letta.mobile.channel.push

import com.letta.mobile.data.push.PushIngress
import com.letta.mobile.data.push.PushInstance
import com.letta.mobile.data.push.policy.PhoneBackgroundDelivery
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/** The connector invokes this non-exported service after validating the distributor token. */
@AndroidEntryPoint
class LettaUnifiedPushService : PushService(), PushIngress {
    @Inject lateinit var transport: AndroidPushTransport
    @Inject lateinit var processor: PushIngress
    @Inject lateinit var backgroundDelivery: PhoneBackgroundDelivery

    override fun onMessage(message: PushMessage, instance: String) = handle(message.content, message.decrypted, instance)

    override fun handle(content: ByteArray, decrypted: Boolean, instance: String) {
        // The connector may deliver on its executor or drain queued callbacks on service connection.
        // Finish the bounded local publication before returning; ingress does not call the network.
        if (!decrypted) {
            processor.handle(EMPTY_PAYLOAD, decrypted = false, instance = instance)
            return
        }
        if (runCatching { backgroundDelivery.allowsIncomingPush() }.getOrDefault(false)) {
            processor.handle(content, decrypted = true, instance = instance)
        }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) =
        transport.endpoint(PushInstance(instance), endpoint)

    override fun onRegistrationFailed(reason: FailedReason, instance: String) = onUnregistered(instance)

    override fun onUnregistered(instance: String) = transport.lost(PushInstance(instance))

    override fun onTempUnavailable(instance: String) = transport.temporarilyUnavailable(PushInstance(instance))

    private companion object {
        val EMPTY_PAYLOAD = ByteArray(0)
    }
}
