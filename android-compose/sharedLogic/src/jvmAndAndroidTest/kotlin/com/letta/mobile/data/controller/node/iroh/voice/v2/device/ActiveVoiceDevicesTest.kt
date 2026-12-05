package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceStanding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class ActiveVoiceDevicesTest {
    @Test
    fun disconnectReservesOwnershipUntilGraceExpires() {
        val devices = ActiveVoiceDevices()
        val epoch = assertNotNull(devices.select("first", false, 0.seconds))
        devices.connectionClosed("first", 1.seconds)
        assertNull(devices.select("second", false, 20.seconds))
        assertEquals(DeviceStanding.NONE, devices.stand("first", 21.seconds))
        assertFalse(devices.isActive("first", epoch, 21.seconds))
    }

    @Test
    fun reconnectKeepsEpochAndTakeoverRequiresOptIn() {
        val devices = ActiveVoiceDevices()
        val epoch = assertNotNull(devices.select("first", false, 0.seconds))
        devices.connectionClosed("first", 1.seconds)
        devices.reconnected("first", 19.seconds)
        assertEquals(epoch, devices.select("first", false, 22.seconds))
        assertNull(devices.select("second", false, 22.seconds))
        assertNotNull(devices.select("second", true, 22.seconds))
        assertFalse(devices.isActive("first", epoch, 22.seconds))
    }
}
