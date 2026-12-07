package com.letta.mobile.data.controller.node.iroh.push

import java.security.cert.CertificateException
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** Enforces the original endpoint's certificate identity in addition to the host's trust policy. */
internal fun pushEndpointTrustManager(host: String, trusted: X509TrustManager): X509TrustManager =
    object : X509TrustManager by trusted {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            trusted.checkServerTrusted(chain, authType)
            if (chain.firstOrNull()?.identifies(host) != true) {
                throw CertificateException("Web Push endpoint certificate identity mismatch")
            }
        }
    }

private fun X509Certificate.identifies(host: String): Boolean {
    if (':' in host || host.all { it in '0'..'9' || it == '.' }) {
        // The JDK compares IP subject alternative names as address bytes, including compressed IPv6.
        return X509CertSelector().apply { addSubjectAlternativeName(IP_ADDRESS, host) }.match(this)
    }
    val name = host.lowercase()
    val suffix = name.substringAfter('.', "")
    val wildcard = if ('.' in suffix) "*.$suffix" else null
    return subjectAlternativeNames.orEmpty().any { entry ->
        val dnsName = (entry.getOrNull(1) as? String)?.lowercase()
        entry.firstOrNull() == DNS_NAME && dnsName != null && (dnsName == name || dnsName == wildcard)
    }
}

private const val DNS_NAME = 2
private const val IP_ADDRESS = 7
