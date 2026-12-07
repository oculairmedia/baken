package com.letta.mobile.data.controller.node.iroh.push

import com.interaso.webpush.VapidKeys
import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.push.wire.WebPushWire
import java.net.InetAddress
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

class PushRoutesTest {
    @TempDir
    lateinit var directory: Path

    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(VapidKeys.generate().applicationServerKey)
    private val owner = paired("owner-endpoint")
    private val other = paired("other-endpoint")
    private val generations = mutableMapOf("owner-endpoint" to 15L, "other-endpoint" to 16L)

    @Test
    fun everyRouteRequiresCurrentPairedChatAccess() = runTest {
        val store = FilePushSubscriptionStore(directory)
        val router = router(store)
        assertEquals(WebPushWire.METHODS, router.registeredMethods)
        assertEquals(setOf(WebPushWire.CAPABILITY), router.featureCapabilities)
        WebPushWire.METHODS.forEach { method ->
            assertEquals(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.forAdminMethod(method))
            val rejected = listOf(
                owner.copy(authenticated = false), owner.copy(pairedDevice = false),
                owner.copy(authenticatedEndpointId = null), owner.copy(grantedCapabilities = emptySet()),
                paired("no-pairing"),
            )
            rejected.forEach { context ->
                val response = router.call(method, context, subscription())
                assertEquals(false, response.getValue("success").jsonPrimitive.boolean)
            }
        }
        val config = router.call(WebPushWire.CONFIG_GET, owner).getValue("result").jsonObject
        assertEquals(JsonPrimitive(key), config["vapidPublicKey"])
        assertEquals(JsonPrimitive(true), config["supported"])
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun contextOwnsRegistrationAndExpiryCannotDeleteAReplacement() = runTest {
        val store = FilePushSubscriptionStore(directory)
        val router = router(store)
        val impersonated = JsonObject(subscription() + ("peerEndpointId" to JsonPrimitive("other-endpoint")))
        assertEquals(JsonPrimitive("invalid_request"), router.call(WebPushWire.SUBSCRIPTION_SET, owner, impersonated)["error"])
        router.call(WebPushWire.SUBSCRIPTION_SET, owner, subscription()).assertSuccess()
        val first = assertNotNull(store.get("owner-endpoint"))
        assertEquals(15L, first.pairingGeneration)
        router.call(WebPushWire.SUBSCRIPTION_SET, other, subscription()).assertSuccess()
        router.call(WebPushWire.SUBSCRIPTION_DELETE, other).assertSuccess()
        assertEquals(first, store.get("owner-endpoint"))
        assertNull(store.get("other-endpoint"))

        router.call(WebPushWire.SUBSCRIPTION_SET, owner, subscription()).assertSuccess()
        val reopened = FilePushSubscriptionStore(directory)
        val replacement = assertNotNull(reopened.get("owner-endpoint"))
        assertNotEquals(first.registrationId, replacement.registrationId)
        assertEquals(false, store.deleteIfCurrent(first))
        assertEquals(replacement, reopened.get("owner-endpoint"))
        assertTrue(store.deleteIfCurrent(replacement))
        assertNull(reopened.get("owner-endpoint"))
    }

    @Test
    fun enrollmentKeepsWholeCharactersWithinTheLabelLimit() = runTest {
        val store = FilePushSubscriptionStore(directory)
        val router = router(store)
        val prefix = "a".repeat(126)
        for ((label, expected) in listOf(prefix + "👋!" to prefix + "👋", prefix + "b👋" to prefix + "b")) {
            val params = JsonObject(subscription() + ("deviceLabel" to JsonPrimitive(label)))
            router.call(WebPushWire.SUBSCRIPTION_SET, owner, params).assertSuccess()
            assertEquals(expected, FilePushSubscriptionStore(directory).get("owner-endpoint")?.deviceLabel)
        }
    }

    @Test
    fun malformedKeysEndpointsAndRevocationDuringValidationAreRefused() = runTest {
        val store = FilePushSubscriptionStore(directory)
        val router = router(store)
        listOf(
            "p256dh" to "not-a-point",
            "p256dh" to Base64.getUrlEncoder().encodeToString(ByteArray(65).apply { this[0] = 4 }),
            "auth" to "short",
            "endpointUrl" to "https://127.0.0.1/secret",
        ).forEach { (field, bad) ->
            val response = router.call(WebPushWire.SUBSCRIPTION_SET, owner, JsonObject(subscription() + (field to JsonPrimitive(bad))))
            assertEquals(JsonPrimitive("invalid_request"), response["error"])
        }
        val revoked = router(store) { generations.remove("owner-endpoint") }
        val response = revoked.call(WebPushWire.SUBSCRIPTION_SET, owner, subscription())
        assertEquals(JsonPrimitive("authz.denied"), response["error"])
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun jvmEnrollmentAndResyncRequireDirectOriginAndPinnedRoutes() = runTest {
        val store = FilePushSubscriptionStore(directory)
        val request = subscription()
        val origin = request.getValue("endpointUrl").jsonPrimitive.content
        val pinned = "https://8.8.4.4/subscriber?token=secret"
        var proxiedTarget: String? = null
        val transport = CioPinnedWebPushTransport(hasProxy = { it == proxiedTarget }) { _, _, _ ->
            error("Enrollment must not send an HTTP request")
        }
        val validator = WebPushEndpointValidator(resolve = {
            listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4)))
        })
        val router = AdminRpcRouter().also {
            PushRoutes.forHost(key, store, generations::get, jvmPushEnrollmentPolicy(validator, transport)).register(it)
        }
        for (target in listOf(origin, pinned)) {
            proxiedTarget = target
            val response = router.call(WebPushWire.SUBSCRIPTION_SET, owner, request)
            assertEquals(JsonPrimitive("push.subscription.unsupported_proxy"), response["error"])
            assertNull(store.get("owner-endpoint"))
        }

        proxiedTarget = null
        router.call(WebPushWire.SUBSCRIPTION_SET, owner, request).assertSuccess()
        val enrolled = assertNotNull(store.get("owner-endpoint"))
        proxiedTarget = pinned
        val resync = router.call(WebPushWire.SUBSCRIPTION_SET, owner, request)
        assertEquals(JsonPrimitive("push.subscription.unsupported_proxy"), resync["error"])
        assertEquals(enrolled.registrationId, store.get("owner-endpoint")?.registrationId)
    }

    private fun router(store: PushSubscriptionStore, duringDns: () -> Unit = {}): AdminRpcRouter =
        AdminRpcRouter().also {
            val validator = WebPushEndpointValidator(resolve = {
                duringDns()
                listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4)))
            })
            PushRoutes.forHost(key, store, generations::get, validator).register(it)
        }

    private fun subscription() = buildJsonObject {
        put("endpointUrl", "https://push.example.test/subscriber?token=secret")
        put("p256dh", key)
        put("auth", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16)))
    }
}

private fun paired(endpoint: String) = AdminRpcRequestContext(
    authenticated = true,
    pairedDevice = true,
    authenticatedEndpointId = endpoint,
    grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ),
)

private suspend fun AdminRpcRouter.call(method: String, context: AdminRpcRequestContext, params: JsonObject? = null): JsonObject =
    Json.parseToJsonElement(dispatch(AdminRpcInvocation("test", method, params, context))).jsonObject

private fun JsonObject.assertSuccess() = assertEquals(JsonPrimitive(true), this["success"])
