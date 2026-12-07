package com.letta.mobile.data.controller.node.iroh.push

import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertFailsWith

class PushEndpointTrustTest {
    private val dns = certificate("dns")
    private val ip = certificate("ip")

    @Test
    fun acceptsTheOriginalHostAndSingleLabelWildcardWhenTheChainIsTrusted() {
        for (host in listOf("PUSH.example.test", "phone.notify.example.test")) {
            pushEndpointTrustManager(host, trusting(dns)).checkServerTrusted(arrayOf(dns), "ECDSA")
        }
        for (host in listOf("192.0.2.9", "2001:db8::9")) {
            pushEndpointTrustManager(host, trusting(ip)).checkServerTrusted(arrayOf(ip), "ECDSA")
        }
    }

    @Test
    fun rejectsAbsentOrMismatchedIdentitiesEvenForTrustedCertificates() {
        for ((host, cert) in listOf(
            "push.example.test" to ip,
            "other.example.test" to dns,
            "nested.phone.notify.example.test" to dns,
            "192.0.2.10" to ip,
            "192.0.2.9" to dns,
        )) {
            assertFailsWith<CertificateException> {
                pushEndpointTrustManager(host, trusting(cert)).checkServerTrusted(arrayOf(cert), "ECDSA")
            }
        }
    }

    @Test
    fun matchingIdentityStillRequiresTheConfiguredTrustAnchor() {
        assertFailsWith<CertificateException> {
            pushEndpointTrustManager("push.example.test", trusting(ip)).checkServerTrusted(arrayOf(dns), "ECDSA")
        }
    }

    private fun certificate(name: String): X509Certificate =
        requireNotNull(javaClass.getResourceAsStream("/webpush/tls/$name.pem")).use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }

    private fun trusting(cert: X509Certificate): X509TrustManager {
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("distributor", cert)
        }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(anchors)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}
