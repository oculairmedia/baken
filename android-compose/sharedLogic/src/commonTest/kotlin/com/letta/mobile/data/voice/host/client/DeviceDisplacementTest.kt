package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.chat.conversations.IrohHost
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.AppServerClientChannel
import com.letta.mobile.data.transport.appserver.AppServerChannel
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceFrame
import com.letta.mobile.data.voice.host.v2.DeviceState
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** The host writes its frames with every default, the frame type included. */
private val hostJson = Json { encodeDefaults = true }

/** The host's `voice_v2_device` push as a typed frame: a standing and a reason, never raw JSON text. */
private fun devicePush(standing: DeviceStanding, reason: DeviceChangeReason? = null): JsonObject =
    hostJson.encodeToJsonElement(DeviceFrame.serializer(), DeviceFrame(state = standing, reason = reason)).jsonObject

/** The same push with the standing as the wire string a newer host could send, which this client does not know. */
private fun unknownStandingPush(): JsonObject = buildJsonObject {
    put("type", JsonPrimitive("voice_v2_device"))
    put("state", JsonPrimitive("something_new"))
}

/** A host link whose pushes the test emits and whose `voice.v2.device.state` answers [standing]; [onAsked] runs when it is asked. */
private class PushingLink(
    private val standing: DeviceStanding = DeviceStanding.STANDBY,
    private val onAsked: () -> Unit = {},
) : HostVoiceLink {
    val pushes = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
    override val devicePushes = pushes
    override val hostCapabilities: Set<String> = emptySet()

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
        onAsked()
        return HostVoiceReply(true, Json.encodeToJsonElement(DeviceState.serializer(), DeviceState(standing)))
    }

    override fun stream(method: String, params: JsonObject) = error("no stream expected")
}

/** Collects what [link] confirms as displaced, with the stamp each carries, while [body] drives the pushes. */
private suspend fun kotlinx.coroutines.test.TestScope.confirmed(
    link: PushingLink,
    stamp: () -> Long,
    body: suspend () -> Unit,
): List<Long> {
    val seen = mutableListOf<Long>()
    val job = launch(start = CoroutineStart.UNDISPATCHED) { link.confirmedDisplacements(stamp).collect { seen += it } }
    body()
    job.cancel()
    return seen
}

/** What a device reads from the host's `voice_v2_device` pushes: only a loss of the selection is a displacement. */
class DeviceDisplacementTest : FunSpec({
    test("a standby push is a displacement, whatever the reason, and an active or unreadable push is not") {
        runTest(UnconfinedTestDispatcher()) {
            val link = PushingLink()
            val seen = mutableListOf<Unit>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { link.displacements().collect { seen += it } }
            link.pushes.emit(devicePush(DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER))
            link.pushes.emit(devicePush(DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED))
            link.pushes.emit(devicePush(DeviceStanding.NONE, DeviceChangeReason.RELEASED))
            link.pushes.emit(unknownStandingPush())
            link.pushes.emit(buildJsonObject { put("type", JsonPrimitive("pins_updated")) })
            job.cancel()
            // The taken-over standby, and a standing this client does not know (read as standby, as the contract says).
            seen.size shouldBe 2
        }
    }

    test("a confirmation carries the stamp read before the host was asked, not the one after") {
        runTest(UnconfinedTestDispatcher()) {
            var stamp = 1L
            // A new session starts while the standing is being read.
            val link = PushingLink(DeviceStanding.STANDBY) { stamp = 2L }
            val seen = confirmed(link, { stamp }) {
                link.pushes.emit(devicePush(DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER))
            }
            seen shouldBe listOf(1L)
        }
    }

    test("a push is not confirmed while the host still says this device is active") {
        runTest(UnconfinedTestDispatcher()) {
            val link = PushingLink(DeviceStanding.ACTIVE)
            val seen = confirmed(link, { 0L }) {
                link.pushes.emit(devicePush(DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER))
            }
            seen shouldBe emptyList()
        }
    }

    test("the production channel hands the host's device push to the voice link") {
        runTest(UnconfinedTestDispatcher()) {
            val host = IrohHost()
            val channel = AppServerClientChannel(host, backgroundScope)
            val frames = mutableListOf<ServerFrame>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { channel.events.toList(frames) }
            val raw = devicePush(DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER)
            host.events.emit(AppServerProtocol.decodeFrame(raw.toString(), AppServerChannel.Stream))
            job.cancel()
            (frames.single() as ServerFrame.Unknown).type shouldBe DEVICE_FRAME_TYPE
        }
    }
})

private const val DEVICE_FRAME_TYPE = "voice_v2_device"
