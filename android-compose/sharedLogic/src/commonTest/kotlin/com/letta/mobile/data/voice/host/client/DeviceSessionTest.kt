package com.letta.mobile.data.voice.host.client

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** Which session a host word about the voice device can be about: only the one that holds the device, under the stamp it was read at. */
class DeviceSessionTest : FunSpec({
    fun holding(): DeviceOwnership = DeviceOwnership.forLoop(DeviceIntent.CLAIM)

    test("a confirmation is about the running session only while it holds the device") {
        val session = DeviceSession()
        session.begin(DeviceOwnership.forCall(DeviceIntent.TAKE_OVER))
        val connecting = session.stamp()
        session.confirms(connecting) shouldBe false
        val ownership = DeviceOwnership.forCall(DeviceIntent.TAKE_OVER)
        session.begin(ownership)
        ownership.spend()
        ownership.accepted()
        session.confirms(session.stamp()) shouldBe true
    }

    test("a stamp read before a new session began, or before the host accepted, confirms nothing") {
        val session = DeviceSession()
        val first = holding().also(session::begin)
        val early = session.stamp()
        session.begin(holding())
        session.confirms(early) shouldBe false
        first.holds shouldBe true
        val pending = DeviceOwnership.forCall(DeviceIntent.TAKE_OVER)
        session.begin(pending)
        val beforeAccept = session.stamp()
        pending.spend()
        pending.accepted()
        session.confirms(beforeAccept) shouldBe false
    }

    test("a refusal seen while a takeover is armed is stale, and one seen after it was spent holds until the session changes") {
        val session = DeviceSession()
        val retried = holding()
        session.begin(retried)
        session.unchanged()() shouldBe true
        retried.begin(DeviceIntent.TAKE_OVER)
        session.unchanged()() shouldBe false
        retried.spend()
        val spent = session.unchanged()
        spent() shouldBe true
        session.renew()
        spent() shouldBe false
    }

    test("a stamp read before a retry no longer names the session, and an ended session confirms nothing") {
        val session = DeviceSession()
        session.begin(holding())
        val before = session.stamp()
        session.renew()
        session.confirms(before) shouldBe false
        session.confirms(session.stamp()) shouldBe true
        session.end()
        session.confirms(session.stamp()) shouldBe false
    }
})
