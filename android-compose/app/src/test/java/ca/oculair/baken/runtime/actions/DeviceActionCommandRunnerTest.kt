package ca.oculair.baken.runtime.actions

import androidx.test.core.app.ApplicationProvider
import ca.oculair.baken.runtime.hardware.AudioStatus
import ca.oculair.baken.runtime.hardware.DeviceHardwareControlProvider
import ca.oculair.baken.runtime.hardware.DeviceHardwareControlTool
import ca.oculair.baken.runtime.hardware.FlashlightCapability
import ca.oculair.baken.runtime.hardware.HardwareCapabilities
import ca.oculair.baken.runtime.hardware.HardwareControlResponse
import ca.oculair.baken.runtime.hardware.HardwareControlStatus
import ca.oculair.baken.runtime.hardware.VibrationCapability
import ca.oculair.baken.runtime.mobileactions.AndroidProviderReadTool
import ca.oculair.baken.runtime.mobileactions.MobileIntentActionTool
import ca.oculair.baken.runtime.sensors.BatterySnapshot
import ca.oculair.baken.runtime.sensors.DeviceSensorReadTool
import ca.oculair.baken.runtime.sensors.DeviceSensorSnapshot
import ca.oculair.baken.runtime.sensors.DeviceSensorSnapshotProvider
import ca.oculair.baken.runtime.sensors.MemorySnapshot
import ca.oculair.baken.runtime.sensors.NetworkSnapshot
import ca.oculair.baken.runtime.sensors.SensorDescriptor
import ca.oculair.baken.runtime.sensors.StorageSnapshot
import ca.oculair.baken.runtime.sensors.ThermalSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DeviceActionCommandRunnerTest {
    private val runner = DeviceActionCommandRunner(
        sensorReadTool = DeviceSensorReadTool(object : DeviceSensorSnapshotProvider {
            override fun snapshot(nowMillis: Long): DeviceSensorSnapshot = sampleSnapshot(nowMillis)
        }),
        mobileActionRegistry = MobileActionRegistry(emptySet(), emptySet(), InMemoryMobileActionAuditSink()),
        mobileIntentActionTool = MobileIntentActionTool(ApplicationProvider.getApplicationContext()),
        hardwareControlTool = DeviceHardwareControlTool(fakeHardwareProvider()),
        providerReadTool = AndroidProviderReadTool(ApplicationProvider.getApplicationContext()),
    )

    @Test
    fun `device catalog returns command descriptors`() {
        val result = Json.parseToJsonElement(runner.runJson("""{"command":"device.catalog"}""")).jsonObject

        assertEquals("device.catalog", result["command"]!!.jsonPrimitive.content)
        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        val commands = result["payload"]!!.jsonObject["commands"]!!.jsonArray
        assertTrue(commands.any { it.jsonObject["command"]!!.jsonPrimitive.content == "sensors.summary" })
        assertTrue(commands.any { it.jsonObject["command"]!!.jsonPrimitive.content == "hardware.capabilities" })
        assertTrue(commands.any { it.jsonObject["command"]!!.jsonPrimitive.content == "intent.dry_run" })
        assertTrue(commands.any { it.jsonObject["command"]!!.jsonPrimitive.content == "intent.execute" })
    }

    @Test
    fun `sensors summary returns command envelope with payload`() {
        val result = Json.parseToJsonElement(runner.runJson("""{"command":"sensors.summary"}""")).jsonObject

        assertEquals("sensors.summary", result["command"]!!.jsonPrimitive.content)
        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        assertEquals("summary", result["payload"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        assertEquals("1", result["payload"]!!.jsonObject["sensorCount"]!!.jsonPrimitive.content)
    }

    @Test
    fun `intent dry run forces dryRun true`() {
        val result = Json.parseToJsonElement(
            runner.runJson(
                """{"command":"intent.dry_run","input":{"tool":"compose_email","to":"ada@example.com"}}"""
            )
        ).jsonObject

        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        val payload = result["payload"]!!.jsonObject
        assertEquals("compose_email", payload["tool"]!!.jsonPrimitive.content)
        assertEquals("true", payload["dryRun"]!!.jsonPrimitive.content)
        assertEquals("false", payload["launched"]!!.jsonPrimitive.content)
    }

    @Test
    fun `intent execute preserves dryRun false`() {
        val result = Json.parseToJsonElement(
            runner.runJson(
                """{"command":"intent.execute","input":{"tool":"compose_email","to":"ada@example.com","dryRun":true}}"""
            )
        ).jsonObject

        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        val payload = result["payload"]!!.jsonObject
        assertEquals("compose_email", payload["tool"]!!.jsonPrimitive.content)
        assertEquals("false", payload["dryRun"]!!.jsonPrimitive.content)
    }

    @Test
    fun `flashlight write command routes to hardware tool`() {
        val result = Json.parseToJsonElement(
            runner.runJson("""{"command":"hardware.flashlight","input":{"enabled":true}}""")
        ).jsonObject

        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        val payload = result["payload"]!!.jsonObject
        assertEquals("set_flashlight", payload["tool"]!!.jsonPrimitive.content)
        assertEquals("false", payload["supported"]!!.jsonPrimitive.content)
        assertTrue(payload.containsKey("flashlight"))
    }

    @Test
    fun `flashlight write command requires enabled input`() {
        val result = Json.parseToJsonElement(runner.runJson("""{"command":"hardware.flashlight"}""")).jsonObject

        assertEquals("false", result["success"]!!.jsonPrimitive.content)
        assertEquals("invalid_input", result["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `hardware capabilities routes to hardware tool`() {
        val result = Json.parseToJsonElement(runner.runJson("""{"command":"hardware.capabilities"}""")).jsonObject

        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        assertTrue(result["payload"]!!.jsonObject.containsKey("flashlight"))
        assertTrue(result["payload"]!!.jsonObject.containsKey("audio"))
    }

    @Test
    fun `unknown command returns stable error envelope`() {
        val result = Json.parseToJsonElement(runner.runJson("""{"command":"nope"}""")).jsonObject

        assertEquals("nope", result["command"]!!.jsonPrimitive.content)
        assertEquals("false", result["success"]!!.jsonPrimitive.content)
        assertEquals("unknown_command", result["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertFalse(result.containsKey("payload"))
    }

    private fun sampleSnapshot(now: Long): DeviceSensorSnapshot = DeviceSensorSnapshot(
        capturedAtMillis = now,
        battery = BatterySnapshot(80, false, null, 31f, 4000),
        thermal = ThermalSnapshot("none"),
        memory = MemorySnapshot(availableBytes = 500, totalBytes = 1000, lowMemory = false),
        storage = StorageSnapshot(availableBytes = 750, totalBytes = 1000),
        network = NetworkSnapshot(isConnected = true, transportTypes = listOf("wifi"), isMetered = false),
        sensors = listOf(
            SensorDescriptor("Accel", "Vendor", 1, "android.sensor.accelerometer", "continuous", false, 1f, 1f, 1f, 1, 1),
        ),
    )

    private fun fakeHardwareProvider(): DeviceHardwareControlProvider = object : DeviceHardwareControlProvider {
        private val caps = HardwareCapabilities(
            flashlight = FlashlightCapability(HardwareControlStatus.UnsupportedHardware, false, reason = "test"),
            vibration = VibrationCapability(HardwareControlStatus.UnsupportedHardware, false, reason = "test"),
            audio = AudioStatus(HardwareControlStatus.Available, currentMusicVolume = 1, maxMusicVolume = 10, ringerMode = "normal", fixedVolume = false, reason = "test"),
        )

        override fun capabilities(): HardwareCapabilities = caps
        override fun setFlashlight(enabled: Boolean, dryRun: Boolean): HardwareControlResponse =
            HardwareControlResponse("set_flashlight", HardwareControlStatus.UnsupportedHardware, false, "test", flashlight = caps.flashlight)
        override fun vibrate(durationMs: Long?, patternMs: List<Long>?): HardwareControlResponse =
            HardwareControlResponse("vibrate", HardwareControlStatus.UnsupportedHardware, false, "test")
        override fun readAudioStatus(): HardwareControlResponse =
            HardwareControlResponse("audio_status", HardwareControlStatus.Available, true, "test", audio = caps.audio)
        override fun adjustMusicVolume(delta: Int?, level: Int?): HardwareControlResponse =
            HardwareControlResponse("adjust_music_volume", HardwareControlStatus.Success, true, "test", audio = caps.audio)
    }
}
