package com.letta.mobile.data.voice.alba.lease

import com.letta.mobile.data.voice.alba.FakeLeaseServer
import com.letta.mobile.data.voice.alba.FakeSidecar
import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.LeaseDenial
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The device lease: select, turn, renew cadence, fencing by epoch, release. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLeaseTest {
    private val phone = AlbaDeviceId("dphone000001")
    private val tablet = AlbaDeviceId("dtablet00002")

    private class Rig(scope: TestScope, val server: FakeSidecar, id: AlbaDeviceId, cadence: LeaseCadence = LeaseCadence()) {
        val losses = mutableListOf<LeaseLossReason>()
        val lease = DeviceLease(server, id, scope, cadence) { losses += it }
    }

    @Test
    fun selectingTakesTheLeaseAndTheFirstEpochIsOne() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, phone)
        assertEquals(SelectOutcome.GRANTED, rig.lease.select())
        assertEquals(LeaseState.Held(LeaseEpoch(1)), rig.lease.state.value)
        rig.lease.stopRenewing()
    }

    @Test
    fun selectingAnotherDeviceBumpsTheEpochAndFencesTheFirst() = runTest {
        val sidecar = FakeSidecar()
        val first = Rig(this, sidecar, phone)
        val second = Rig(this, sidecar, tablet)
        first.lease.select()
        second.lease.select()
        assertEquals(LeaseEpoch(2), second.lease.epoch)
        val denied = first.lease.turn()
        assertEquals(TurnClaim.Denied(LeaseDenial.STANDBY), denied)
        assertEquals(listOf(LeaseLossReason.TAKEN_OVER), first.losses)
        assertEquals(LeaseState.Free(LeaseFocus.OTHER), first.lease.state.value)
        first.lease.stopRenewing()
        second.lease.stopRenewing()
    }

    @Test
    fun aTurnIsGrantedOnlyToTheOwnerWithItsEpoch() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, phone)
        rig.lease.select()
        assertEquals(TurnClaim.Granted(LeaseEpoch(1)), rig.lease.turn())
        rig.lease.stopRenewing()
    }

    @Test
    fun aTurnWithNobodyActiveIsDeniedAsNoActiveDevice() = runTest {
        val rig = Rig(this, FakeSidecar(), phone)
        assertEquals(TurnClaim.Denied(LeaseDenial.NO_ACTIVE_DEVICE), rig.lease.turn())
        assertEquals(LeaseState.Free(LeaseFocus.NONE), rig.lease.state.value)
        assertTrue(rig.losses.isEmpty(), "never held it, so nothing was lost")
    }

    @Test
    fun aTurnWhileTheSidecarIsUnreachableSaysSo() = runTest {
        val sidecar = FakeSidecar().apply { leaseFailure = AlbaException(AlbaFailure.UNREACHABLE) }
        val claim = Rig(this, sidecar, phone).lease.turn()
        assertIs<TurnClaim.Unreachable>(claim)
    }

    @Test
    fun selectReportsAnUnreachableSidecarSeparatelyFromARefusal() = runTest {
        val sidecar = FakeSidecar().apply { leaseFailure = AlbaException(AlbaFailure.TIMED_OUT) }
        assertEquals(SelectOutcome.UNREACHABLE, Rig(this, sidecar, phone).lease.select())
    }

    @Test
    fun renewalRunsEveryFiveSecondsWhileArmedAndEverySecondInATurn() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, phone)
        rig.lease.select()
        fun renews() = sidecar.lease.log.count { it.startsWith("renew") }
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(0, renews())
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, renews(), "armed: one renew after 5 s")
        rig.lease.setInTurn(true)
        advanceTimeBy(5_000)
        runCurrent()
        val afterSwitch = renews()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(afterSwitch + 3, renews(), "in a turn: one renew per second")
        rig.lease.stopRenewing()
    }

    @Test
    fun aStaleRenewDropsTheEpochAndReportsTheLoss() = runTest {
        val sidecar = FakeSidecar()
        val phoneRig = Rig(this, sidecar, phone)
        phoneRig.lease.select()
        sidecar.lease.owner = tablet
        sidecar.lease.epoch = 2
        phoneRig.lease.setInTurn(true)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(listOf(LeaseLossReason.TAKEN_OVER), phoneRig.losses)
        assertEquals(null, phoneRig.lease.epoch)
        val before = sidecar.lease.log.size
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(before, sidecar.lease.log.size, "no renew after the loss")
    }

    @Test
    fun anExpiredLeaseIsReportedAsExpiredNotTakenOver() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, phone)
        rig.lease.select()
        sidecar.lease.owner = null
        rig.lease.setInTurn(true)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(listOf(LeaseLossReason.EXPIRED), rig.losses)
    }

    @Test
    fun aFencedSocketOrStreamDropsTheEpoch() = runTest {
        val rig = Rig(this, FakeSidecar(), phone)
        rig.lease.select()
        rig.lease.fence()
        assertEquals(listOf(LeaseLossReason.FENCED), rig.losses)
        assertEquals(null, rig.lease.epoch)
        rig.lease.fence()
        assertEquals(1, rig.losses.size, "a second fence has nothing to drop")
    }

    @Test
    fun releaseGivesTheLeaseBackAndAStaleReleaseIsHarmless() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, phone)
        rig.lease.select()
        rig.lease.release()
        assertEquals(null, sidecar.lease.owner)
        assertEquals(LeaseState.Free(), rig.lease.state.value)
        assertEquals(listOf(LeaseLossReason.RELEASED), rig.losses)
        rig.lease.release()
        assertEquals(1, sidecar.lease.log.count { it.startsWith("release") }, "nothing held, nothing sent")
    }

    @Test
    fun aStandbyDevicePollsWhoOwnsTheLease() = runTest {
        val sidecar = FakeSidecar()
        Rig(this, sidecar, tablet).lease.also { it.select(); it.stopRenewing() }
        val rig = Rig(this, sidecar, phone)
        assertEquals(LeaseFocus.OTHER, rig.lease.poll())
        assertEquals(LeaseState.Free(LeaseFocus.OTHER), rig.lease.state.value)
        sidecar.lease.owner = null
        assertEquals(LeaseFocus.NONE, rig.lease.poll())
    }

    @Test
    fun epochsOnlyGrowAndOnlyWhenTheOwnerChanges() = runTest {
        val server = FakeLeaseServer()
        assertEquals(1, server.handle(com.letta.mobile.data.voice.alba.wire.LeaseOp.SELECT, phone, null).body.epoch?.value)
        assertEquals(1, server.handle(com.letta.mobile.data.voice.alba.wire.LeaseOp.SELECT, phone, null).body.epoch?.value, "re-select keeps it")
        assertEquals(2, server.handle(com.letta.mobile.data.voice.alba.wire.LeaseOp.SELECT, tablet, null).body.epoch?.value)
        assertEquals(3, server.handle(com.letta.mobile.data.voice.alba.wire.LeaseOp.SELECT, phone, null).body.epoch?.value)
    }
}
