package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.transport.api.AppServerClientChannel
import com.letta.mobile.data.transport.appserver.AppServerChannel
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.chat.conversations.IrohHost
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
import kotlinx.serialization.json.jsonObject

/** What a device reads from the host's `voice_v2_device` pushes: only a loss of the selection is a displacement. */
class DeviceDisplacementTest : FunSpec({
    fun push(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    fun linkOf(pushes: MutableSharedFlow<JsonObject>) = object : HostVoiceLink {
        override val devicePushes = pushes
        override val hostCapabilities: Set<String> = emptySet()
        override suspend fun call(method: String, params: JsonObject) = error("no call expected")
        override fun stream(method: String, params: JsonObject) = error("no stream expected")
    }

    test("a standby push is a displacement, whatever the reason, and an active or unreadable push is not") {
        runTest(UnconfinedTestDispatcher()) {
            val pushes = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
            val seen = mutableListOf<Unit>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { linkOf(pushes).displacements().collect { seen += it } }
            pushes.emit(push("""{"type":"voice_v2_device","state":"standby","reason":"taken_over"}"""))
            pushes.emit(push("""{"type":"voice_v2_device","state":"active","reason":"selected"}"""))
            pushes.emit(push("""{"type":"voice_v2_device","state":"none","reason":"released"}"""))
            pushes.emit(push("""{"type":"voice_v2_device","state":"something_new"}"""))
            pushes.emit(push("""{"type":"voice_v2_device","state":7}"""))
            pushes.emit(push("""{"type":"pins_updated","state":"standby"}"""))
            job.cancel()
            // taken_over standby, and a standing this client does not know (read as standby, as the contract says).
            seen.size shouldBe 2
        }
    }

    test("a confirmation carries the stamp read before the host was asked, not the one after") {
        runTest(UnconfinedTestDispatcher()) {
            val pushes = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
            var stamp = 1L
            val link = object : HostVoiceLink {
                override val devicePushes = pushes
                override val hostCapabilities: Set<String> = emptySet()
                override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
                    // A new session starts while the standing is being read.
                    stamp = 2L
                    return HostVoiceReply(true, Json.parseToJsonElement("""{"state":"standby"}"""))
                }
                override fun stream(method: String, params: JsonObject) = error("no stream expected")
            }
            val seen = mutableListOf<Long>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                link.confirmedDisplacements { stamp }.collect { seen += it }
            }
            pushes.emit(push("""{"type":"voice_v2_device","state":"standby","reason":"taken_over"}"""))
            job.cancel()
            seen shouldBe listOf(1L)
        }
    }

    test("a push is not confirmed while the host still says this device is active") {
        runTest(UnconfinedTestDispatcher()) {
            val pushes = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
            val link = object : HostVoiceLink {
                override val devicePushes = pushes
                override val hostCapabilities: Set<String> = emptySet()
                override suspend fun call(method: String, params: JsonObject) =
                    HostVoiceReply(true, Json.parseToJsonElement("""{"state":"active"}"""))
                override fun stream(method: String, params: JsonObject) = error("no stream expected")
            }
            val seen = mutableListOf<Long>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { link.confirmedDisplacements { 0L }.collect { seen += it } }
            pushes.emit(push("""{"type":"voice_v2_device","state":"standby","reason":"taken_over"}"""))
            job.cancel()
            seen shouldBe emptyList()
        }
    }

    test("the production channel hands the host's device push to the voice link") {
        runTest(UnconfinedTestDispatcher()) {
            val host = IrohHost()
            val channel = AppServerClientChannel(host, backgroundScope)
            val frames = mutableListOf<ServerFrame>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { channel.events.toList(frames) }
            val raw = push("""{"type":"voice_v2_device","state":"standby","reason":"taken_over"}""")
            host.events.emit(AppServerProtocol.decodeFrame(raw.toString(), AppServerChannel.Stream))
            job.cancel()
            (frames.single() as ServerFrame.Unknown).type shouldBe "voice_v2_device"
        }
    }
})
