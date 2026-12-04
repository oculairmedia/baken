package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceFrame
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.PairedPeerId
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json

/** An active-device registry under test, with the events it pushed and the stops it announced. */
internal class DevicesUnderTest(
    /** The registry. */
    val devices: ActiveVoiceDevices,
    /** Every transition delivered to the sink, in order. */
    val delivered: List<DeviceTransition>,
    /** Every (peer, epoch) announced through [ActiveVoiceDevices.onStopped], in order. */
    val stopped: List<Pair<PairedPeerId, Long>>,
)

internal val PHONE = PairedPeerId("phone-endpoint-0001")
internal val TABLET = PairedPeerId("tablet-endpoint-0002")
internal val WATCH = PairedPeerId("watch-endpoint-0003")

/** The subject of [ActiveVoiceDevicesContractSpec]; [build] receives the sink the registry must deliver to. */
internal fun devicesSubject(name: String, build: (DeviceEventSink) -> ActiveVoiceDevices): ContractSubject<DevicesUnderTest> =
    ContractSubject(
        name = name,
        create = {
            val delivered = CopyOnWriteArrayList<DeviceTransition>()
            val stopped = CopyOnWriteArrayList<Pair<PairedPeerId, Long>>()
            val devices = build { delivered += it }
            devices.onStopped { peer, epoch -> stopped += peer to epoch }
            DevicesUnderTest(devices, delivered, stopped)
        },
    )

/**
 * The laws every [ActiveVoiceDevices] satisfies: one active device at a time, an explicit takeover displaces the other and
 * bumps the fencing epoch, a stale epoch never passes the fence, a connection that ends frees the device, and the
 * displaced and selected devices are told, once each. Liveness needs no heartbeat: nothing here renews anything.
 */
internal abstract class ActiveVoiceDevicesContractSpec(
    subject: ContractSubject<DevicesUnderTest>,
) : ContractSpec<DevicesUnderTest>(subject, { deviceLaws() })

private fun ContractScope<DevicesUnderTest>.deviceLaws() {
    law("nobody is active at first") {
        devices.stand(PHONE) shouldBe DeviceStand.NoneActive
        devices.isActive(PHONE, 0) shouldBe false
    }
    law("selecting makes the device active at the epoch it was given") {
        val epoch = devices.select(PHONE)
        devices.stand(PHONE) shouldBe DeviceStand.Active(epoch)
        devices.isActive(PHONE, epoch) shouldBe true
    }
    law("every other device is on standby while one is active") {
        devices.select(PHONE)
        devices.stand(TABLET) shouldBe DeviceStand.Standby
        devices.stand(WATCH) shouldBe DeviceStand.Standby
    }
    law("a takeover displaces the active device and bumps the epoch") {
        val first = devices.select(PHONE)
        val second = devices.select(TABLET)
        (second > first) shouldBe true
        devices.stand(PHONE) shouldBe DeviceStand.Standby
        devices.stand(TABLET) shouldBe DeviceStand.Active(second)
    }
    law("the epoch fence refuses a displaced device even if it asks again with its old epoch") {
        val first = devices.select(PHONE)
        devices.select(TABLET)
        devices.isActive(PHONE, first) shouldBe false
        devices.select(PHONE)
        devices.isActive(PHONE, first) shouldBe false
    }
    law("selecting the device that is already active changes nothing") {
        val first = devices.select(PHONE)
        delivered.size shouldBe 1
        devices.select(PHONE) shouldBe first
        delivered.size shouldBe 1
        devices.stand(PHONE) shouldBe DeviceStand.Active(first)
    }
    law("release frees the device and leaves nobody active") {
        devices.select(PHONE)
        devices.release(PHONE) shouldBe true
        devices.stand(PHONE) shouldBe DeviceStand.NoneActive
        devices.stand(TABLET) shouldBe DeviceStand.NoneActive
    }
    law("a device that is not active cannot release the one that is") {
        val epoch = devices.select(PHONE)
        devices.release(TABLET) shouldBe false
        devices.stand(PHONE) shouldBe DeviceStand.Active(epoch)
    }
    law("the epoch after a release is never one the released device can reuse") {
        val first = devices.select(PHONE)
        devices.release(PHONE)
        val second = devices.select(PHONE)
        (second > first) shouldBe true
        devices.isActive(PHONE, first) shouldBe false
    }
    law("a connection that ends frees its device, and only that device") {
        val epoch = devices.select(PHONE)
        devices.connectionClosed(TABLET) shouldBe false
        devices.stand(PHONE) shouldBe DeviceStand.Active(epoch)
        devices.connectionClosed(PHONE) shouldBe true
        devices.stand(PHONE) shouldBe DeviceStand.NoneActive
    }
    law("the selected device is told selected, and the displaced one is told standby, with the new epoch") {
        devices.select(PHONE)
        val epoch = devices.select(TABLET)
        delivered.map { it.peer to it.standing } shouldBe listOf(
            PHONE to DeviceStanding.ACTIVE,
            PHONE to DeviceStanding.STANDBY,
            TABLET to DeviceStanding.ACTIVE,
        )
        delivered.last().epoch shouldBe epoch
    }
    law("a stop is announced once with the epoch the device held, for a takeover, a release and a closed connection") {
        val first = devices.select(PHONE)
        val second = devices.select(TABLET)
        devices.release(TABLET)
        val third = devices.select(WATCH)
        devices.connectionClosed(WATCH)
        stopped shouldBe listOf(PHONE to first, TABLET to second, WATCH to third)
    }
    law("a failing sink never breaks the registry") {
        // The sink installed by the subject records; a second registry with a throwing sink is checked in its own test.
        devices.select(PHONE).shouldBeInstanceOf<Long>()
    }
}

/** The in-memory registry: the one implementation, with its sink and push framing checked beside the laws. */
internal class InMemoryActiveVoiceDevicesContractSpec : ActiveVoiceDevicesContractSpec(
    devicesSubject("InMemoryActiveVoiceDevices") { sink -> InMemoryActiveVoiceDevices(sink) },
)

/** What the pushed frame carries. */
internal class PushedDeviceEventsTest : io.kotest.core.spec.style.FunSpec({
    test("the frame names its type, the standing and the reason, and nothing else (no epoch)") {
        val frame = PushedDeviceEvents.frame(DeviceTransition(PHONE, DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED, 4))
        val json = Json.parseToJsonElement(frame) as kotlinx.serialization.json.JsonObject
        json.keys shouldBe setOf("type", "state", "reason")
        (json["type"] as kotlinx.serialization.json.JsonPrimitive).content shouldBe "voice_v2_device"
        val decoded = Json.decodeFromString(DeviceFrame.serializer(), frame)
        decoded.state shouldBe DeviceStanding.ACTIVE
        decoded.reason shouldBe DeviceChangeReason.SELECTED
    }
    test("a wire standing or reason this build does not know reads as unknown") {
        Json.decodeFromString(DeviceStanding.serializer(), "\"sleeping\"") shouldBe DeviceStanding.UNKNOWN
        Json.decodeFromString(DeviceChangeReason.serializer(), "\"teleported\"") shouldBe DeviceChangeReason.UNKNOWN
        Json.decodeFromString(DeviceStanding.serializer(), "\"active\"") shouldBe DeviceStanding.ACTIVE
    }
    test("a sink that throws never breaks the registry") {
        val devices = InMemoryActiveVoiceDevices { error("push channel down") }
        val epoch = devices.select(PHONE)
        devices.select(TABLET)
        devices.stand(PHONE) shouldBe DeviceStand.Standby
        devices.isActive(PHONE, epoch) shouldBe false
    }
})
