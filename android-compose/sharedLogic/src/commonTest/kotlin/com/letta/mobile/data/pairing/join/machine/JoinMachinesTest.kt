package com.letta.mobile.data.pairing.join.machine

import com.letta.mobile.data.pairing.join.ComparisonCode
import com.letta.mobile.data.pairing.join.JoinFixtures.NOW_SEC
import com.letta.mobile.data.pairing.join.JoinFixtures.host
import com.letta.mobile.data.pairing.join.JoinFixtures.hostNonce
import com.letta.mobile.data.pairing.join.JoinFixtures.otherHost
import com.letta.mobile.data.pairing.join.JoinFixtures.otherNonce
import com.letta.mobile.data.pairing.join.JoinFixtures.request
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import kotlin.test.Test
import kotlin.test.assertEquals

class JoinMachinesTest {
    private val showing = BrowserJoinState.ShowingCode(request)
    private val code = ComparisonCode.of(host, request, hostNonce)
    private val waiting = BrowserJoinState.Waiting(request, host, code)
    private val admitted = BrowserJoinState.Admitted(request, host)
    private val deadline = JoinPolicy.browserDeadlineSec(request)

    private class Step<S, E>(val name: String, val from: S, val event: E, val to: S)

    @Test
    fun browserTransitions() {
        val welcome = BrowserJoinEvent.Welcome(host, request.nonce, hostNonce)
        val steps = listOf<Step<BrowserJoinState, BrowserJoinEvent>>(
            Step("welcome shows the code", showing, welcome, waiting),
            Step("a welcome for another QR is ignored", showing, BrowserJoinEvent.Welcome(host, otherNonce, hostNonce), showing),
            Step("admission before a welcome is ignored", showing, BrowserJoinEvent.AdmittedBy(host), showing),
            Step("a second welcome cannot switch host", waiting, BrowserJoinEvent.Welcome(otherHost, request.nonce, hostNonce), waiting),
            Step("the welcoming host admits", waiting, BrowserJoinEvent.AdmittedBy(host), admitted),
            Step("another host cannot admit", waiting, BrowserJoinEvent.AdmittedBy(otherHost), waiting),
            Step("the welcoming host refuses", waiting, BrowserJoinEvent.RefusedBy(host), refused(JoinRefusal.HOST_REFUSED)),
            Step("another host cannot refuse", waiting, BrowserJoinEvent.RefusedBy(otherHost), waiting),
            Step("the person sees different codes", waiting, BrowserJoinEvent.CodeMismatch, refused(JoinRefusal.CODE_MISMATCH)),
            Step("still in time", showing, BrowserJoinEvent.Tick(deadline - 1), showing),
            Step("the QR expires", showing, BrowserJoinEvent.Tick(deadline), BrowserJoinState.Expired(request)),
            Step("waiting expires", waiting, BrowserJoinEvent.Tick(deadline), BrowserJoinState.Expired(request)),
            Step("admitted is final", admitted, BrowserJoinEvent.RefusedBy(host), admitted),
            Step("admitted never expires", admitted, BrowserJoinEvent.Tick(deadline + 1), admitted),
        )
        steps.forEach { assertEquals(it.to, BrowserJoinMachine.next(it.from, it.event), it.name) }
    }

    @Test
    fun phoneStartsFromAScan() {
        val link = JoinRequestCodec.encode(request)
        val cases = mapOf(
            link to PhoneApproveState.Scanned(request),
            "meridian://pair?qr=letta-qr-v1.x" to PhoneApproveState.Failed(ApproveFailure.NOT_A_JOIN_CODE),
            JoinRequestCodec.encode(request.copy(createdAtSec = NOW_SEC - 1_000)) to PhoneApproveState.Failed(ApproveFailure.EXPIRED),
            JoinRequestCodec.encode(request.copy(createdAtSec = NOW_SEC + 1_000)) to PhoneApproveState.Failed(ApproveFailure.CLOCK_WRONG),
        )
        cases.forEach { (raw, state) -> assertEquals(state, PhoneApproveMachine.start(raw, NOW_SEC), raw) }
    }

    @Test
    fun phoneTransitions() {
        val scanned = PhoneApproveState.Scanned(request)
        val confirming = PhoneApproveState.Confirming(request, host, code, "p1")
        val admitting = PhoneApproveState.Admitting(request, host, "p1")
        val done = PhoneApproveState.Done(request, host)
        val unreachable = PhoneApproveState.Failed(ApproveFailure.BROWSER_UNREACHABLE)
        val notAllowed = PhoneApproveState.Failed(ApproveFailure.NOT_ALLOWED)
        val late = NOW_SEC + JoinPolicy.QR_TTL_SEC + JoinPolicy.CLOCK_SKEW_SEC + 1
        val steps = listOf<Step<PhoneApproveState, PhoneApproveEvent>>(
            Step("the host is pending: show the code", scanned, PhoneApproveEvent.HostPending(host, hostNonce, "p1"), confirming),
            Step("cannot approve before a code is shown", scanned, PhoneApproveEvent.Approve, scanned),
            Step("the browser is unreachable", scanned, PhoneApproveEvent.HostFailed(ApproveFailure.BROWSER_UNREACHABLE), unreachable),
            Step("approve", confirming, PhoneApproveEvent.Approve, admitting),
            Step("a stale pending answer is ignored", confirming, PhoneApproveEvent.HostPending(otherHost, hostNonce, "p2"), confirming),
            Step("the code times out", confirming, PhoneApproveEvent.Tick(late), PhoneApproveState.Failed(ApproveFailure.EXPIRED)),
            Step("cancel", confirming, PhoneApproveEvent.Cancel, PhoneApproveState.Failed(ApproveFailure.CANCELLED)),
            Step("an early admitted answer is ignored", confirming, PhoneApproveEvent.HostAdmitted, confirming),
            Step("the host stored the grant", admitting, PhoneApproveEvent.HostAdmitted, done),
            Step("the host refused the grant", admitting, PhoneApproveEvent.HostFailed(ApproveFailure.NOT_ALLOWED), notAllowed),
            Step("done is final", done, PhoneApproveEvent.Cancel, done),
            Step("failed is final", unreachable, PhoneApproveEvent.HostPending(host, hostNonce, "p1"), unreachable),
        )
        steps.forEach { assertEquals(it.to, PhoneApproveMachine.next(it.from, it.event), it.name) }
    }

    private fun refused(reason: JoinRefusal): BrowserJoinState = BrowserJoinState.Refused(request, reason)
}
