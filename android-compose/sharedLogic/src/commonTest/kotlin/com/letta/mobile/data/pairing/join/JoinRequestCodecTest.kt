package com.letta.mobile.data.pairing.join

import com.letta.mobile.data.pairing.join.JoinFixtures.NOW_SEC
import com.letta.mobile.data.pairing.join.JoinFixtures.request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JoinRequestCodecTest {
    private val node = "22".repeat(32)
    private val nonceText = "AAECAwQFBgcICQoLDA0ODw"

    /** Independently computed with Python's base64 module. */
    private val chromeName = "Q2hyb21lIG9uIFdpbmRvd3M"

    @Test
    fun encodesTheDocumentedLinkExactly() {
        assertEquals(
            "meridian://join?t=letta-join-v1.$node.$nonceText.$NOW_SEC.$chromeName",
            JoinRequestCodec.encode(request),
        )
    }

    @Test
    fun roundTripsAndAcceptsTheBarePayloadAndAnUpperCaseScheme() {
        val link = JoinRequestCodec.encode(request)
        listOf(link, link.removePrefix(JoinRequestCodec.LINK_PREFIX), "  MERIDIAN://JOIN?t=" + link.substringAfter("?t=") + " ")
            .forEach { assertEquals(ParsedJoin.Valid(request), JoinRequestCodec.parse(it), it) }
    }

    @Test
    fun rejectsBadInputWithTheRightReason() {
        val cases = mapOf(
            "https://example.com/" to JoinFormatError.NOT_A_JOIN_CODE,
            "meridian://pair?qr=letta-qr-v1.abc" to JoinFormatError.NOT_A_JOIN_CODE,
            "letta-join-v2.$node.$nonceText.1.$chromeName" to JoinFormatError.NOT_A_JOIN_CODE,
            "letta-join-v1.$node.$nonceText.1" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.1.$chromeName.extra" to JoinFormatError.MALFORMED,
            "letta-join-v1.${"2".repeat(63)}.$nonceText.1.$chromeName" to JoinFormatError.MALFORMED,
            "letta-join-v1.${"g".repeat(64)}.$nonceText.1.$chromeName" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.AAECAwQFBgcICQoLDA0O.1.$chromeName" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.-1.$chromeName" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.12345678901.$chromeName" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.1.%%%" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.1.${"QUFB".repeat(17)}" to JoinFormatError.MALFORMED,
            "letta-join-v1.$node.$nonceText.1._w" to JoinFormatError.MALFORMED,
        )
        cases.forEach { (raw, error) -> assertEquals(ParsedJoin.Invalid(error), JoinRequestCodec.parse(raw), raw) }
    }

    @Test
    fun theLongestLinkFitsTheStatedBound() {
        val longest = request.copy(displayName = "x".repeat(200), createdAtSec = 9_999_999_999L)
        val link = JoinRequestCodec.encode(longest)
        assertEquals(JoinRequestCodec.MAX_LINK_CHARS, link.length)
    }

    @Test
    fun displayNamesAreCleanedOfInvisibleAndControlCharacters() {
        val cases = mapOf(
            "Chrome on Windows" to "Chrome on Windows",
            "  Chrome \t on\nWindows  " to "Chrome on Windows",
            "Bank" + '\u202E' + "lanoisseforp" to "Banklanoisseforp",
            "Chr" + '\u200B' + "ome" to "Chrome",
            "" to JoinDisplayName.FALLBACK,
            "\u0007\u0008" to JoinDisplayName.FALLBACK,
            "é".repeat(30) to "é".repeat(24),
        )
        cases.forEach { (raw, shown) -> assertEquals(shown, JoinDisplayName.clean(raw), raw) }
    }

    @Test
    fun toStringNeverShowsTheNonce() {
        assertFalse(nonceText in request.toString())
        assertFalse(nonceText in JoinFixtures.nonce.toString())
        assertTrue(JoinFixtures.browser.hex in request.toString())
    }

    @Test
    fun freshnessFollowsThePolicyBoundaries() {
        val ttl = JoinPolicy.QR_TTL_SEC + JoinPolicy.CLOCK_SKEW_SEC
        val cases = listOf(
            NOW_SEC to JoinFreshness.FRESH,
            NOW_SEC + ttl to JoinFreshness.FRESH,
            NOW_SEC + ttl + 1 to JoinFreshness.EXPIRED,
            NOW_SEC - JoinPolicy.CLOCK_SKEW_SEC to JoinFreshness.FRESH,
            NOW_SEC - JoinPolicy.CLOCK_SKEW_SEC - 1 to JoinFreshness.FROM_THE_FUTURE,
        )
        cases.forEach { (now, expected) -> assertEquals(expected, JoinPolicy.check(request, now), "now=$now") }
    }
}
