package com.letta.mobile.data.controller.node.iroh.push

import com.interaso.webpush.VapidKeys
import com.interaso.webpush.WebPush
import com.interaso.webpush.WebPushStatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Interaso only builds RFC 8291 ciphertext and VAPID headers. HTTP belongs to the shared JVM transport. */
internal class InterasoWebPushSender(
    keys: VapidKeys,
    private val validator: WebPushEndpointValidator,
    private val transport: PinnedWebPushTransport = CioPinnedWebPushTransport(),
) : WebPushSender {
    private val webPush = WebPush("mailto:push@baken.local", keys)

    override suspend fun send(
        subscription: WebPushSubscription,
        payload: ByteArray,
        options: WebPushDeliveryOptions,
    ): WebPushSendResult = withContext(Dispatchers.IO) {
        try {
            require(payload.size <= MAX_PAYLOAD)
            require(options.ttlSeconds >= 0)
            require(options.topic?.let(TOPIC::matches) != false)
            val endpoint = validator.resolveEndpoint(subscription.endpointUrl)
                ?: return@withContext WebPushSendResult.TransientFailure(null, "invalid_endpoint")
            val p256dh = requireNotNull(decodePushPublicKey(subscription.p256dh))
            val auth = requireNotNull(decodePushKey(subscription.auth, 16))
            val request = PinnedWebPushRequest(endpoint)
            val headers = webPush.getHeaders(
                request.vapidAudience, options.ttlSeconds, options.topic, WebPush.Urgency.valueOf(options.urgency.name),
            )
            val status = transport.post(request, headers, webPush.getBody(payload, p256dh, auth))
            classify(status)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsupportedWebPushProxy) {
            WebPushSendResult.TransientFailure(null, "unsupported_proxy")
        } catch (_: IllegalArgumentException) {
            WebPushSendResult.TransientFailure(null, "invalid_delivery")
        } catch (_: Exception) {
            WebPushSendResult.TransientFailure(null, "delivery_failed")
        }
    }

    private fun classify(status: Int): WebPushSendResult = try {
        when (webPush.getSubscriptionState(status)) {
            WebPush.SubscriptionState.ACTIVE -> WebPushSendResult.Delivered
            WebPush.SubscriptionState.EXPIRED -> WebPushSendResult.SubscriptionExpired
        }
    } catch (_: WebPushStatusException) {
        WebPushSendResult.TransientFailure(status, "distributor_status")
    }

    private companion object {
        const val MAX_PAYLOAD = 2048
        val TOPIC = Regex("[A-Za-z0-9_-]{1,32}")
    }
}
