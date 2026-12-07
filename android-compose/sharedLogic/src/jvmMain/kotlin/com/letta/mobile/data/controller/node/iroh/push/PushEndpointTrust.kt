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
    if (':' in host || NUMERIC_HOST.matches(host)) {
        // The JDK compares IP subject alternative names as address bytes, including compressed IPv6.
        return X509CertSelector().apply { addSubjectAlternativeName(IP_ADDRESS, host) }.match(this)
    }
    val name = host.lowercase()
    val suffix = name.substringAfter('.', "")
    val wildcard = if ('.' in suffix) "*.$suffix" else null
    val permitted = setOfNotNull(name, wildcard)
    return subjectAlternativeNames.orEmpty().asSequence()
        .filter { it.firstOrNull() == DNS_NAME }
        .mapNotNull { it.getOrNull(1) as? String }
        .any { it.lowercase() in permitted }
}

private val NUMERIC_HOST = Regex("[0-9.]+")
private const val DNS_NAME = 2
private const val IP_ADDRESS = 7
