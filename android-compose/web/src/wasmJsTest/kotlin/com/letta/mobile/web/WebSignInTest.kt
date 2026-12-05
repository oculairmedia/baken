package com.letta.mobile.web

import com.letta.mobile.data.pairing.join.browserDisplayName
import kotlin.test.Test
import kotlin.test.assertEquals

/** The name a signing-in browser offers the approver: a hint read from its user agent. */
class WebSignInTest {
    @Test
    fun namesTheBrowserAndSystemFromTheUserAgent() {
        val cases = mapOf(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36" to
                "Chrome on Windows",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 Edg/131.0" to
                "Edge on Windows",
            "Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0" to "Firefox on Linux",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15" to
                "Safari on macOS",
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36" to
                "Chrome on Android",
            "curl/8" to "Browser",
        )
        cases.forEach { (agent, name) -> assertEquals(name, browserDisplayName(agent), agent) }
    }
}
