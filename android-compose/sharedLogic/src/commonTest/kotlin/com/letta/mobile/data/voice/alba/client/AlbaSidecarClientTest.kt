package com.letta.mobile.data.voice.alba.client

import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AlbaSidecarUrl
import com.letta.mobile.data.voice.alba.wire.AutoEndReport
import com.letta.mobile.data.voice.alba.wire.JobStatus
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseOp
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.alba.wire.TriageRoute
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The sidecar client: request shapes, status handling, retry rules R21 and R22, streamed speech. */
class AlbaSidecarClientTest {
    private val device = AlbaDeviceId("dphone000001")
    private val epoch = LeaseEpoch(3)
    private val rid = TriageRid("rid-1")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private class Recorder {
        val requests = mutableListOf<HttpRequestData>()
        val pauses = mutableListOf<Duration>()
    }

    private fun client(recorder: Recorder, retry: AlbaRetryPolicy = AlbaRetryPolicy(), handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        AlbaSidecarClient(
            MockEngine { request -> recorder.requests += request; handler(request) },
            AlbaSidecarUrl("https://voice.example.invalid:8444"),
            retry = retry,
            pause = { recorder.pauses += it },
        )

    private fun MockRequestHandleScope.ok(body: String, status: HttpStatusCode = HttpStatusCode.OK) = respond(body, status, json)

    private val decision = """{"route":"direct","why":"lookup","job":"j7","ack":"One sec."}"""

    private suspend fun AlbaSidecarClient.triageOnce() = triage(rid, device, epoch, ByteArray(44), null, takeover = false)

    private fun wavHeader(rate: Int = 24_000): ByteArray {
        val h = ByteArray(44)
        "RIFF".encodeToByteArray().copyInto(h, 0)
        h.fill(0xFF.toByte(), 4, 8)
        "WAVEfmt ".encodeToByteArray().copyInto(h, 8)
        h[16] = 16; h[20] = 1; h[22] = 1
        h[24] = (rate and 0xFF).toByte(); h[25] = (rate shr 8 and 0xFF).toByte(); h[26] = (rate shr 16 and 0xFF).toByte()
        val byteRate = rate * 2
        h[28] = (byteRate and 0xFF).toByte(); h[29] = (byteRate shr 8 and 0xFF).toByte(); h[30] = (byteRate shr 16 and 0xFF).toByte()
        h[32] = 2; h[34] = 16
        "data".encodeToByteArray().copyInto(h, 36)
        h.fill(0xFF.toByte(), 40, 44)
        return h
    }

    @Test
    fun leasePostsTheOpDeviceAndEpochAsJson() = runTest {
        val recorder = Recorder()
        val reply = client(recorder) { ok("""{"granted":true,"epoch":4,"ttl_s":20.0,"changed":true,"ok":true,"active":"you"}""") }
            .lease(LeaseOp.SELECT, device, null)
        assertEquals(200, reply.status)
        assertEquals(LeaseEpoch(4), reply.body.epoch)
        val request = recorder.requests.single()
        assertEquals(HttpMethod.Post, request.method)
        assertEquals("/hf/lease", request.url.encodedPath)
        val sent = request.body.toString()
        assertTrue(request.body.contentType.toString().startsWith("application/json"))
        assertEquals(device.value, (request.body as io.ktor.http.content.TextContent).text.substringAfter("\"device\":\"").substringBefore('"'))
        assertTrue("\"op\":\"select\"" in (request.body as io.ktor.http.content.TextContent).text && "epoch" !in (request.body as io.ktor.http.content.TextContent).text, sent)
    }

    @Test
    fun aStaleRenewIsReturnedAsA409ReplyNotThrown() = runTest {
        val reply = client(Recorder()) { ok("""{"ok":false,"active":"other","ttl_s":20.0}""", HttpStatusCode.Conflict) }
            .lease(LeaseOp.RENEW, device, epoch)
        assertEquals(409, reply.status)
        assertEquals(false, reply.body.ok)
    }

    @Test
    fun a409OnAnyOtherLeaseOpIsALeaseLostFailure() = runTest {
        val error = assertFailsWith<AlbaException> {
            client(Recorder()) { ok("""{"ok":false}""", HttpStatusCode.Conflict) }.lease(LeaseOp.TURN, device, epoch)
        }
        assertEquals(AlbaFailure.LEASE_LOST, error.failure)
    }

    @Test
    fun anUnreachableSidecarIsAFixedCodeFailureNamingNoAddress() = runTest {
        val error = assertFailsWith<AlbaException> {
            client(Recorder()) { throw RuntimeException("connect to voice.example.invalid failed") }.lease(LeaseOp.STATE, device, null)
        }
        assertEquals(AlbaFailure.UNREACHABLE, error.failure)
        assertTrue("voice.example" !in error.message.orEmpty())
    }

    @Test
    fun partialPostsRawBytesWithTheLeaseInTheQuery() = runTest {
        val recorder = Recorder()
        val reply = client(recorder) { ok("""{"ok":true,"spec":true}""") }.partial(rid, device, epoch, byteArrayOf(1, 2, 3, 4), pause = true)
        assertTrue(reply.ok)
        val url = recorder.requests.single().url
        assertEquals("/hf/partial", url.encodedPath)
        assertEquals("rid-1", url.parameters["rid"])
        assertEquals("dphone000001", url.parameters["device"])
        assertEquals("3", url.parameters["epoch"])
        assertEquals("1", url.parameters["pause"])
        assertEquals("application/octet-stream", recorder.requests.single().body.contentType.toString())
    }

    @Test
    fun partialWithoutALeaseIsALeaseLostFailure() = runTest {
        val error = assertFailsWith<AlbaException> {
            client(Recorder()) { ok("""{"error":"lease"}""", HttpStatusCode.Conflict) }.partial(rid, device, epoch, ByteArray(2), false)
        }
        assertEquals(AlbaFailure.LEASE_LOST, error.failure)
    }

    @Test
    fun triageSendsTheRidTheDeviceTheEpochAndAMultipartAudioPart() = runTest {
        val recorder = Recorder()
        val response = client(recorder) { ok(decision) }.triage(rid, device, epoch, ByteArray(44), "User: hi\nAlba: hello", takeover = true)
        assertEquals(TriageRoute.DIRECT, response.routeKind)
        val request = recorder.requests.single()
        assertEquals("/hf/triage", request.url.encodedPath)
        assertEquals("rid-1", request.url.parameters["rid"])
        assertEquals("1", request.url.parameters["takeover"])
        assertEquals("3", request.url.parameters["epoch"])
        assertTrue(request.body.contentType.toString().startsWith("multipart/form-data"))
    }

    @Test
    fun triageRetriesATransportFailureWithTheSameRidAndGrowingDelay() = runTest {
        val recorder = Recorder()
        var calls = 0
        val response = client(recorder) { if (++calls < 3) throw RuntimeException("reset") else ok(decision) }.triageOnce()
        assertEquals(TriageRoute.DIRECT, response.routeKind)
        assertEquals(3, recorder.requests.size, "R21: up to three attempts")
        assertTrue(recorder.requests.all { it.url.parameters["rid"] == "rid-1" }, "every attempt reuses the request id")
        assertEquals(listOf(Duration.parse("300ms"), Duration.parse("600ms")), recorder.pauses)
    }

    @Test
    fun triageGivesUpAfterThreeAttemptsWithTheLastFailure() = runTest {
        val recorder = Recorder()
        val error = assertFailsWith<AlbaException> { client(recorder) { throw RuntimeException("down") }.triageOnce() }
        assertEquals(AlbaFailure.UNREACHABLE, error.failure)
        assertEquals(3, recorder.requests.size)
    }

    @Test
    fun aTriage502IsRetriedAndThenReturnedAsAnErrorDecision() = runTest {
        val recorder = Recorder()
        val response = client(recorder) { ok("""{"route":"error","error":"RuntimeError: Jev HTTP 503"}""", HttpStatusCode.BadGateway) }.triageOnce()
        assertEquals(TriageRoute.ERROR, response.routeKind)
        assertEquals(3, recorder.requests.size)
    }

    @Test
    fun aTriage502ThenASuccessReturnsTheSuccess() = runTest {
        var calls = 0
        val response = client(Recorder()) {
            if (++calls == 1) ok("""{"route":"error","error":"x"}""", HttpStatusCode.BadGateway) else ok(decision)
        }.triageOnce()
        assertEquals(TriageRoute.DIRECT, response.routeKind)
    }

    @Test
    fun aTriage409IsNeverRetried() = runTest {
        val recorder = Recorder()
        val error = assertFailsWith<AlbaException> { client(recorder) { ok("""{"error":"lease"}""", HttpStatusCode.Conflict) }.triageOnce() }
        assertEquals(AlbaFailure.LEASE_LOST, error.failure)
        assertEquals(1, recorder.requests.size)
        assertTrue(recorder.pauses.isEmpty())
    }

    @Test
    fun aBusyDecisionIsAnOrdinaryAnswerAndNotRetried() = runTest {
        val recorder = Recorder()
        val response = client(recorder) { ok("""{"route":"busy","why":"standby"}""") }.triageOnce()
        assertEquals(TriageRoute.BUSY, response.routeKind)
        assertEquals(1, recorder.requests.size)
    }

    @Test
    fun anAnswerThatIsNotJsonIsABadResponseNotACrash() = runTest {
        val error = assertFailsWith<AlbaException> { client(Recorder()) { ok("<html>proxy error</html>") }.triageOnce() }
        assertEquals(AlbaFailure.BAD_RESPONSE, error.failure)
    }

    @Test
    fun jobPollsAskForTheWaitAndRetryTransportFailuresUpToSixTimes() = runTest {
        val recorder = Recorder()
        var calls = 0
        val status = client(recorder) { if (++calls < 6) throw RuntimeException("reset") else ok("""{"id":"j7","status":"done","answer":"Sunny."}""") }
            .job(AlbaJobId("j7"), 25.seconds)
        assertEquals(JobStatus.DONE, status.jobStatus)
        assertEquals(6, recorder.requests.size, "R22: up to six attempts")
        assertEquals("25", recorder.requests.first().url.parameters["wait"])
        assertEquals("/hf/job/j7", recorder.requests.first().url.encodedPath)
    }

    @Test
    fun aJob404IsAnUnknownStatusNotAFailure() = runTest {
        val status = client(Recorder()) { ok("""{"status":"unknown"}""", HttpStatusCode.NotFound) }.job(AlbaJobId("gone"), 1.seconds)
        assertEquals(JobStatus.UNKNOWN, status.jobStatus)
    }

    @Test
    fun theJobWaitIsCappedAtThirtySeconds() = runTest {
        val recorder = Recorder()
        client(recorder) { ok("""{"status":"working"}""") }.job(AlbaJobId("j7"), 90.seconds)
        assertEquals("30", recorder.requests.single().url.parameters["wait"])
    }

    @Test
    fun liveTurnSendsTheAudioAndTheAssistantTail() = runTest {
        val recorder = Recorder()
        val answer = client(recorder) { ok("""{"ending":0.91,"words":3,"question":false,"stt_ms":300,"jev_ms":90}""") }
            .liveTurn(device, epoch, ByteArray(44), "See you later.")
        assertEquals(0.91, answer.ending)
        assertEquals("/hf/live_turn", recorder.requests.single().url.encodedPath)
        assertTrue(recorder.requests.single().body.contentType.toString().startsWith("multipart/form-data"))
    }

    @Test
    fun liveTurnIsNotRetried() = runTest {
        val recorder = Recorder()
        assertFailsWith<AlbaException> { client(recorder) { throw RuntimeException("x") }.liveTurn(device, epoch, ByteArray(44), "") }
        assertEquals(1, recorder.requests.size)
    }

    @Test
    fun autoEndPostsTheCounters() = runTest {
        val recorder = Recorder()
        client(recorder) { ok("""{"ok":true}""") }.autoEnd(AutoEndReport("ended", "conversation_over", 3000))
        assertEquals("/hf/auto_end", recorder.requests.single().url.encodedPath)
    }

    @Test
    fun jobSpeechDecodesTheChunkedWavWithPlaceholderSizesAcrossArbitrarySplits() = runTest {
        val samples = ShortArray(100) { (it * 100).toShort() }
        val bytes = ByteArray(samples.size * 2) { i -> if (i % 2 == 0) (samples[i / 2].toInt() and 0xFF).toByte() else (samples[i / 2].toInt() shr 8).toByte() }
        val body = wavHeader() + bytes
        val recorder = Recorder()
        val parts = client(recorder) {
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("audio/wav"), "X-Text-Chars" to listOf("170")))
        }.jobSpeech(AlbaJobId("j7"), device, epoch).toList()
        val start = assertIs<AlbaSpeechPart.Started>(parts.first()).start
        assertEquals(170, start.textChars)
        assertEquals(false, start.cached)
        val decoded = parts.filterIsInstance<AlbaSpeechPart.Audio>().flatMap { it.chunk.samples.toList() }
        assertEquals(samples.toList(), decoded)
        assertTrue(parts.filterIsInstance<AlbaSpeechPart.Audio>().all { it.chunk.format.sampleRateHz == 24_000 })
        val url = recorder.requests.single().url
        assertEquals("/hf/job/j7/speech", url.encodedPath)
        assertEquals("3", url.parameters["epoch"])
    }

    @Test
    fun aSpeech409IsALeaseLostFailureAndIsNeverRetried() = runTest {
        val recorder = Recorder()
        val error = assertFailsWith<AlbaException> {
            client(recorder) { ok("""{"error":"lease"}""", HttpStatusCode.Conflict) }.jobSpeech(AlbaJobId("j7"), device, epoch).toList()
        }
        assertEquals(AlbaFailure.LEASE_LOST, error.failure)
        assertEquals(1, recorder.requests.size)
    }

    @Test
    fun aSpeechStreamThatFailsBeforeAnyAudioIsRetriedAndOneThatFailsAfterIsNot() = runTest {
        val recorder = Recorder()
        var calls = 0
        val good = wavHeader() + ByteArray(40)
        val parts = client(recorder) {
            if (++calls < 3) respond("", HttpStatusCode.ServiceUnavailable) else respond(ByteReadChannel(good), HttpStatusCode.OK)
        }.tts("Let me check.", device, epoch).toList()
        assertEquals(3, recorder.requests.size)
        assertTrue(parts.any { it is AlbaSpeechPart.Audio })
    }

    @Test
    fun ttsPostsTheTextWithTheDeviceAndEpoch() = runTest {
        val recorder = Recorder()
        client(recorder) { respond(ByteReadChannel(wavHeader() + ByteArray(8)), HttpStatusCode.OK) }.tts("Let me check.", device, epoch).toList()
        val body = (recorder.requests.single().body as io.ktor.http.content.TextContent).text
        assertTrue("\"text\":\"Let me check.\"" in body && "\"epoch\":3" in body && "\"device\":\"dphone000001\"" in body, body)
        assertEquals("/hf/tts", recorder.requests.single().url.encodedPath)
    }

    @Test
    fun aTtsWithoutAnEpochCarriesNoLeaseFields() = runTest {
        val recorder = Recorder()
        client(recorder) { respond(ByteReadChannel(wavHeader() + ByteArray(8)), HttpStatusCode.OK) }.tts("Your timer is done.", null, null).toList()
        val body = (recorder.requests.single().body as io.ktor.http.content.TextContent).text
        assertTrue("epoch" !in body && "device" !in body, body)
    }

    @Test
    fun aCachedAckIsMarkedCached() = runTest {
        val parts = client(Recorder()) {
            respond(ByteReadChannel(wavHeader() + ByteArray(8)), HttpStatusCode.OK, headersOf("X-TTS-Cache", "hit"))
        }.tts("One sec.", device, epoch).toList()
        assertEquals(true, assertIs<AlbaSpeechPart.Started>(parts.first()).start.cached)
    }

    @Test
    fun theBaseUrlPathIsKept() = runTest {
        val recorder = Recorder()
        val mock = MockEngine { request -> recorder.requests += request; respond("""{"ok":true}""", HttpStatusCode.OK, json) }
        AlbaSidecarClient(mock, AlbaSidecarUrl("https://host.example.invalid/alba/")).autoEnd(AutoEndReport("ended", "x", 1))
        assertEquals("/alba/hf/auto_end", recorder.requests.single().url.encodedPath)
    }
}
