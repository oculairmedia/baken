package com.letta.mobile.data.controller.node.iroh.push

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WebPushEndpointValidatorTest {
    @Test
    fun malformedAndLiteralEndpointsDoNotReachDns() {
        val validator = WebPushEndpointValidator(resolve = { error("Unexpected DNS lookup") })
        listOf(
            "http://push.example.test/token",
            "https://name@push.example.test/token",
            "https://push.example.test/token#fragment",
            "https://push.example.test:65536/token",
            "https://localhost/token",
            "https://127.0.0.1/token",
            "https://2130706433/token",
            "https://[::ffff:127.0.0.1]/token",
            "https://push.example.test/" + "a".repeat(2048),
        ).forEach { assertNull(validator.resolveEndpoint(it)) }
    }

    @Test
    fun privateAndNonRoutableAnswersAreRejectedEvenWhenMixedWithPublicAnswers() {
        val public = InetAddress.getByName("8.8.4.4")
        listOf("10.0.0.1", "100.64.0.1", "169.254.169.254", "192.168.1.3", "127.0.0.1", "fc00::1", "fe80::1", "::1").forEach {
            val validator = WebPushEndpointValidator(resolve = { listOf(public, InetAddress.getByName(it)) })
            assertNull(validator.resolveEndpoint(ENDPOINT), it)
        }
    }

    @Test
    fun ipv6SpecialUseAssignmentsStayDeniedWhileNearbyGlobalAddressesRemainUsable() {
        listOf("2001::1", "2001:1ff::1", "2001:db8::1", "2002::1", "3fff::1").forEach { ip ->
            val validator = WebPushEndpointValidator(resolve = { listOf(InetAddress.getByName(ip)) })
            assertNull(validator.resolveEndpoint(ENDPOINT), ip)
        }
        listOf("2001:200::1", "2001:db9::1", "3ffe::1").forEach { ip ->
            val validator = WebPushEndpointValidator(resolve = { listOf(InetAddress.getByName(ip)) })
            assertNotNull(validator.resolveEndpoint(ENDPOINT), ip)
        }
    }

    @Test
    fun lanOptInIsExactAndCannotEnableLinkLocalDestinations() {
        val lan = InetAddress.getByName("192.168.1.20")
        val validator = WebPushEndpointValidator(setOf("push.example.test")) { listOf(lan) }
        assertNotNull(validator.resolveEndpoint(ENDPOINT))
        assertNull(validator.resolveEndpoint("https://sub.push.example.test/endpoint"))
        val linkLocal = WebPushEndpointValidator(setOf("push.example.test")) { listOf(InetAddress.getByName("169.254.169.254")) }
        assertNull(linkLocal.resolveEndpoint(ENDPOINT))
    }

    @Test
    fun thePinnedDestinationRetainsTheOriginalAuthorityAndRawPath() {
        val validator = WebPushEndpointValidator(resolve = { listOf(InetAddress.getByName("8.8.4.4")) })
        val resolved = assertNotNull(validator.resolveEndpoint("https://push.example.test:8443/a%2Fb?token=x%2Fy"))
        val request = PinnedWebPushRequest(resolved)
        assertEquals("https://8.8.4.4:8443/a%2Fb?token=x%2Fy", request.connectionUrl)
        assertEquals("push.example.test:8443", request.authority)
        assertEquals("push.example.test", request.serverName)
    }

    private companion object {
        const val ENDPOINT = "https://push.example.test/endpoint"
    }
}
