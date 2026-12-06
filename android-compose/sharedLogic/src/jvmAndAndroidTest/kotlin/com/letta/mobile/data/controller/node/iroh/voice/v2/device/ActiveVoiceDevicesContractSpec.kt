package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceFrame
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** An active-device registry under test, with a hand-set clock, the transitions it pushed and the stops it announced. */
internal class DevicesUnderTest(
    /** The registry. */
    val devices: ActiveVoiceDevices,
    /** Every transition delivered to the sink, in order. */
    val delivered: List<DeviceTransition>,
    /** Every (peer, epoch) announced through [ActiveVoiceDevices.onStopped], in order. */
    val stopped: List<Pair<String, Long>>,
    private val clock: Array<Duration>,
) {
    /** Moves the registry's clock forward by [by]. */
    fun advance(by: Duration) {
        clock[0] = clock[0] + by
    }
}

private val GRACE: Duration = HostVoiceV2Wire.DEVICE_GRACE_MS.milliseconds

internal const val PHONE = "phone-endpoint-0001"
internal const val TABLET = "tablet-endpoint-0002"
internal const val WATCH = "watch-endpoint-0003"

/** The subject of [ActiveVoiceDevicesContractSpec]; [build] receives the sink and the clock the registry must use. */
internal fun devicesSubject(
    name: String,
    build: (DeviceEventSink, () -> Duration) -> ActiveVoiceDevices,
): ContractSubject<DevicesUnderTest> = ContractSubject(
    name = name,
    create = {
        val delivered = CopyOnWriteArrayList<DeviceTransition>()
        val stopped = CopyOnWriteArrayList<Pair<String, Long>>()
        val clock = arrayOf(Duration.ZERO)
        val devices = build({ delivered += it }) { clock[0] }
        devices.onStopped { peer, epoch -> stopped += peer to epoch }
        DevicesUnderTest(devices, delivered, stopped, clock)
    },
)

/**
 * The laws of the active-device registry: one active device at a time; a takeover is explicit, displaces the other and bumps
 * the fencing epoch; a stale epoch never passes the fence; a dropped connection keeps the device active only for the grace;
 * the displaced and selected devices are told, once each, and every stop is announced with the epoch the device held.
 */
internal abstract class ActiveVoiceDevicesContractSpec(
    subject: ContractSubject<DevicesUnderTest>,
) : ContractSpec<DevicesUnderTest>(subject, {
    selectionLaws()
    graceLaws()
    announcementLaws()
})

private fun ContractScope<DevicesUnderTest>.selectionLaws() {
    law("nobody is active at first") {
        devices.stand(PHONE) shouldBe DeviceStand.NoneActive
        devices.isActive(PHONE, 0) shouldBe false
    }
    law("selecting makes the device active at the epoch it was given, and every other device standby") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.stand(PHONE) shouldBe DeviceStand.Active(epoch)
        devices.isActive(PHONE, epoch) shouldBe true
        devices.stand(TABLET) shouldBe DeviceStand.Standby
    }
    law("without takeover another device cannot select while one is active") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.select(TABLET, takeover = false).shouldBeNull()
        devices.isActive(PHONE, epoch) shouldBe true
    }
    law("a takeover displaces the active device and bumps the epoch") {
        val first = devices.select(PHONE, takeover = false).shouldNotBeNull()
        val second = devices.select(TABLET, takeover = true).shouldNotBeNull()
        (second > first) shouldBe true
        devices.stand(PHONE) shouldBe DeviceStand.Standby
        devices.isActive(PHONE, first) shouldBe false
    }
    law("selecting the active device again keeps its epoch and tells nobody") {
        val first = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.select(PHONE, takeover = true) shouldBe first
        delivered.size shouldBe 1
    }
    law("a device that is not active cannot release the one that is, and a release leaves nobody active") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.release(TABLET) shouldBe false
        devices.isActive(PHONE, epoch) shouldBe true
        devices.release(PHONE) shouldBe true
        devices.stand(TABLET) shouldBe DeviceStand.NoneActive
    }
    law("an epoch is never reused after a release") {
        val first = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.release(PHONE)
        val second = devices.select(PHONE, takeover = false).shouldNotBeNull()
        (second > first) shouldBe true
        devices.isActive(PHONE, first) shouldBe false
    }
}

private fun ContractScope<DevicesUnderTest>.graceLaws() {
    law("a dropped connection keeps the device active until the grace ends") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.connectionClosed(PHONE)
        advance(GRACE - 1.seconds)
        devices.select(TABLET, takeover = false).shouldBeNull()
        advance(2.seconds)
        devices.isActive(PHONE, epoch) shouldBe false
        devices.stand(TABLET) shouldBe DeviceStand.NoneActive
    }
    law("a device back within its grace keeps its epoch") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.connectionClosed(PHONE)
        advance(5.seconds)
        devices.stand(PHONE) shouldBe DeviceStand.Active(epoch)
        advance(GRACE)
        devices.isActive(PHONE, epoch) shouldBe true
    }
    law("another device's dropped connection changes nothing") {
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.connectionClosed(TABLET)
        advance(60.seconds)
        devices.isActive(PHONE, epoch) shouldBe true
    }
}

private fun ContractScope<DevicesUnderTest>.announcementLaws() {
    law("the displaced device is told it is standby and the selected one that it is active") {
        devices.select(PHONE, takeover = false)
        val epoch = devices.select(TABLET, takeover = true).shouldNotBeNull()
        delivered.map { Triple(it.peer, it.standing, it.reason) } shouldBe listOf(
            Triple(PHONE, DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED),
            Triple(PHONE, DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER),
            Triple(TABLET, DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED),
        )
        delivered.last().epoch shouldBe epoch
    }
    law("a stop is announced once with the epoch held, for a takeover, a release and a grace that ran out") {
        val first = devices.select(PHONE, takeover = false).shouldNotBeNull()
        val second = devices.select(TABLET, takeover = true).shouldNotBeNull()
        devices.release(TABLET)
        val third = devices.select(WATCH, takeover = false).shouldNotBeNull()
        devices.connectionClosed(WATCH)
        advance(GRACE)
        devices.stand(WATCH)
        stopped shouldBe listOf(PHONE to first, TABLET to second, WATCH to third)
        delivered.last().reason shouldBe DeviceChangeReason.DISCONNECTED
    }
}

/** The one registry, over a hand-set clock. */
internal class ActiveVoiceDevicesRegistryContractSpec : ActiveVoiceDevicesContractSpec(
    devicesSubject("ActiveVoiceDevices") { sink, clock -> ActiveVoiceDevices(sink, now = clock) },
)

/** What the pushed frame carries, and that a failing sink or listener never breaks the registry. */
internal class PushedDeviceEventsTest : FunSpec({
    test("the frame is the contract's device frame: type, standing and reason, and no other device") {
        val frame = PushedDeviceEvents.frame(DeviceTransition(TABLET, DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER, 4))
        val json = Json.parseToJsonElement(frame) as JsonObject
        json.keys shouldBe setOf("type", "state", "reason")
        val decoded = Json.decodeFromString(DeviceFrame.serializer(), frame)
        decoded.type shouldBe HostVoiceV2Wire.DEVICE_FRAME_TYPE
        decoded.state shouldBe DeviceStanding.STANDBY
        decoded.reason shouldBe DeviceChangeReason.TAKEN_OVER
    }
    test("a sink and a listener that throw never break the registry") {
        val devices = ActiveVoiceDevices({ error("push channel down") })
        devices.onStopped { _, _ -> error("listener down") }
        val epoch = devices.select(PHONE, takeover = false).shouldNotBeNull()
        devices.select(TABLET, takeover = true)
        devices.stand(PHONE) shouldBe DeviceStand.Standby
        devices.isActive(PHONE, epoch) shouldBe false
    }
})
