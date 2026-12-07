package com.letta.mobile.data.controller.node.iroh.push

import com.interaso.webpush.VapidKeys
import com.letta.mobile.data.push.wire.WebPushCard
import java.math.BigInteger
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class InterasoWebPushSenderTest {
    private val recipient = VapidKeys.generate()
    private val auth = ByteArray(16) { it.toByte() }
    private val endpoint = "https://push.example.test/endpoint?private=token"
    private val subscription = WebPushSubscription(
        peerEndpointId = "paired-peer",
        endpointUrl = endpoint,
        p256dh = base64(recipient.applicationServerKey),
        auth = base64(auth),
        updatedAtMs = 1,
        registrationId = "current-registration",
        pairingGeneration = 2,
    )
    private val validator = WebPushEndpointValidator(resolve = { listOf(InetAddress.getByName("8.8.4.4")) })

    @Test
    fun encryptedBodyRecoversTheExactCardWithTheRecipientKeys() = runTest {
        val card = WebPushCard.TurnReply(
            agentId = "assistant",
            conversationId = "conversation",
            messageId = "reply",
            preview = "Private reply 👋",
        )
        val bytes = Json.encodeToString(WebPushCard.serializer(), card).encodeToByteArray()
        val sender = InterasoWebPushSender(VapidKeys.generate(), validator) { request, headers, encrypted ->
            assertEquals(endpoint, request.originUrl)
            assertEquals("https://8.8.4.4/endpoint?private=token", request.connectionUrl)
            assertEquals("push.example.test", request.serverName)
            assertEquals("aes128gcm", headers["Content-Encoding"])
            assertEquals("120", headers["TTL"])
            assertEquals("high", headers["Urgency"])
            assertEquals("thread", headers["Topic"])
            assertTrue(headers.getValue("Authorization").startsWith("vapid t="))
            assertFalse(encrypted.decodeToString().contains("Private reply"))
            assertContentEquals(bytes, decryptPush(encrypted, recipient, auth))
            201
        }
        val options = WebPushDeliveryOptions(120, "thread", WebPushUrgency.High)
        assertEquals(WebPushSendResult.Delivered, sender.send(subscription, bytes, options))
    }

    @Test
    fun signsTheSerializedOriginWhilePostingTheOriginalPathAndQuery() = runTest {
        for ((port, audience) in listOf(443 to "https://push.example.test", 8443 to "https://push.example.test:8443")) {
            val url = "HTTPS://PUSH.example.test:$port/sub%2Fid?opaque=a%2Bb"
            val sender = InterasoWebPushSender(VapidKeys.generate(), validator) { request, headers, _ ->
                assertEquals(url, request.originUrl)
                assertEquals("https://8.8.4.4:$port/sub%2Fid?opaque=a%2Bb", request.connectionUrl)
                val token = headers.getValue("Authorization").substringAfter("vapid t=").substringBefore(',')
                val claims = Json.parseToJsonElement(Base64.getUrlDecoder().decode(token.split('.')[1]).decodeToString())
                assertEquals(audience, claims.jsonObject.getValue("aud").jsonPrimitive.content)
                201
            }
            val options = WebPushDeliveryOptions(60, null, WebPushUrgency.Normal)
            assertEquals(WebPushSendResult.Delivered, sender.send(subscription.copy(endpointUrl = url), byteArrayOf(42), options))
        }
    }

    @Test
    fun anUnsupportedProxyRouteDoesNotOpenAConnection() = runTest {
        for (configured in listOf(endpoint, "https://8.8.4.4/endpoint?private=token")) {
            val transport = CioPinnedWebPushTransport(hasProxy = { it == configured }) { _, _, _ ->
                error("A proxy route must never call the HTTP transport")
            }
            val sender = InterasoWebPushSender(VapidKeys.generate(), validator, transport)
            val outcome = sender.send(subscription, byteArrayOf(42), WebPushDeliveryOptions(60, null, WebPushUrgency.Normal))
            assertEquals(WebPushSendResult.TransientFailure(null, "unsupported_proxy"), outcome)
        }
    }

    @Test
    fun unexpectedResponsesStayRedactedAndExpiredResourcesAreClassifiedSeparately() = runTest {
        var status = 410
        val sender = InterasoWebPushSender(VapidKeys.generate(), validator) { _, _, _ -> status }
        val options = WebPushDeliveryOptions(60, null, WebPushUrgency.Low)
        assertEquals(WebPushSendResult.SubscriptionExpired, sender.send(subscription, byteArrayOf(42), options))
        status = 302
        val response = assertIs<WebPushSendResult.TransientFailure>(
            sender.send(subscription, byteArrayOf(42), options),
        )
        assertEquals(302, response.statusCode)
        assertFalse(response.toString().contains(endpoint))
    }
}

// Independent receiver side of RFC 8291, parsing the aes128gcm record before deriving the receiver key.
private fun decryptPush(body: ByteArray, recipient: VapidKeys, auth: ByteArray): ByteArray {
    val buffer = ByteBuffer.wrap(body)
    val salt = ByteArray(16).also { buffer.get(it) }
    assertEquals(4096, buffer.int)
    val sender = ByteArray(buffer.get().toInt() and 0xff).also { buffer.get(it) }
    val x = BigInteger(1, sender.copyOfRange(1, 33))
    val y = BigInteger(1, sender.copyOfRange(33, 65))
    val senderKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), recipient.publicKey.params))
    val shared = KeyAgreement.getInstance("ECDH").apply {
        init(recipient.privateKey)
        doPhase(senderKey, true)
    }.generateSecret()
    val info = "WebPush: info\u0000".encodeToByteArray() + recipient.applicationServerKey + sender
    val input = hmac(hmac(auth, shared), info + byteArrayOf(1))
    val extract = hmac(salt, input)
    val key = hmac(extract, "Content-Encoding: aes128gcm\u0000\u0001".encodeToByteArray()).copyOf(16)
    val nonce = hmac(extract, "Content-Encoding: nonce\u0000\u0001".encodeToByteArray()).copyOf(12)
    return Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val record = doFinal(ByteArray(buffer.remaining()).also { buffer.get(it) })
        assertEquals(2.toByte(), record.last())
        record.copyOf(record.size - 1)
    }
}

private fun hmac(key: ByteArray, input: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(input)
}

private fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
