package com.letta.mobile.data.pairing.join

import com.letta.mobile.data.pairing.join.JoinFixtures.browser
import com.letta.mobile.data.pairing.join.JoinFixtures.host
import com.letta.mobile.data.pairing.join.JoinFixtures.hostNonce
import com.letta.mobile.data.pairing.join.JoinFixtures.otherHost
import com.letta.mobile.data.pairing.join.JoinFixtures.otherNonce
import com.letta.mobile.data.pairing.join.JoinFixtures.request
import com.letta.mobile.data.pairing.join.machine.BrowserJoinEvent
import com.letta.mobile.data.pairing.join.machine.BrowserJoinMachine
import com.letta.mobile.data.pairing.join.machine.BrowserJoinState
import com.letta.mobile.data.pairing.join.machine.PhoneApproveEvent
import com.letta.mobile.data.pairing.join.machine.PhoneApproveMachine
import com.letta.mobile.data.pairing.join.machine.PhoneApproveState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ComparisonCodeTest {
    @Test
    fun matchesTheIndependentlyComputedVector() {
        // Python: sha256(b"meridian-join-code-v1" + 0x11*32 + 0x22*32 + bytes(range(16)) + bytes(range(100,116))),
        // first four bytes big-endian, mod 10^6, six digits.
        assertEquals("072053", ComparisonCode.of(host, request, hostNonce).digits)
    }

    @Test
    fun thePhoneAndTheBrowserAgreeWhenTheyHoldTheSameValues() {
        val start = PhoneApproveMachine.start(JoinRequestCodec.encode(request), JoinFixtures.NOW_SEC)
        val phone = PhoneApproveMachine.next(start, PhoneApproveEvent.HostPending(host, hostNonce, "p1")) as PhoneApproveState.Confirming
        val welcome = BrowserJoinEvent.Welcome(host, request.nonce, hostNonce)
        val browserSide = BrowserJoinMachine.next(BrowserJoinState.ShowingCode(request), welcome) as BrowserJoinState.Waiting
        assertEquals(phone.code, browserSide.code)
    }

    @Test
    fun changingAnyInputChangesTheCode() {
        val base = ComparisonCode.of(host, request, hostNonce)
        val otherHostNonce = checkNotNull(HostNonce.of(JoinFixtures.counting(from = 7)))
        val variants = mapOf(
            "host" to ComparisonCode.of(otherHost, request, hostNonce),
            "browser" to ComparisonCode.of(host, request.copy(browser = otherHost), hostNonce),
            "nonce" to ComparisonCode.of(host, request.copy(nonce = otherNonce), hostNonce),
            "host nonce" to ComparisonCode.of(host, request, otherHostNonce),
        )
        variants.forEach { (input, code) -> assertNotEquals(base, code, input) }
    }

    @Test
    fun theDisplayNameAndTimeAreNotPartOfTheCode() {
        val renamed = request.copy(displayName = "Something else", createdAtSec = 1)
        assertEquals(ComparisonCode.of(host, request, hostNonce), ComparisonCode.of(host, renamed, hostNonce))
        assertEquals(browser, renamed.browser)
    }

    @Test
    fun codesAreAlwaysSixDigits() {
        (0 until 200).forEach { seed ->
            val nonce = checkNotNull(HostNonce.of(JoinFixtures.counting(from = seed * 17)))
            val digits = ComparisonCode.of(host, request, nonce).digits
            assertEquals(6, digits.length, digits)
            assertEquals(true, digits.all { it in '0'..'9' }, digits)
        }
    }
}
