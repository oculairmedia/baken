package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveContextTest {
    private val rows = Json.parseToJsonElement(
        """[{"id":"a","role":"assistant","content":[{"type":"text","text":"1. Linux\n2. Windows"}]},
            {"id":"u","role":"user","content":[{"type":"text","text":"No preference yet"}]}]""",
    ).jsonArray

    private val request = LiveContextRequest(VoiceCallId("call"), AgentId("agent"), ConversationId("chat"))
    private val allowed = AdminRpcRequestContext(
        authenticated = true,
        authorizedConversationIds = setOf("chat"),
        authorizedAgentIds = setOf("agent"),
        grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ),
    )

    @Test fun capturedStoredTurnWithAutomaticRemindersProducesContext() = runTest {
        val stored = Json.parseToJsonElement(
            checkNotNull(javaClass.getResource("/exact-tool-turns.json")).readText(),
        ).jsonArray.last().jsonObject.getValue("message").jsonObject
        val response = com.letta.mobile.data.transport.appserver.AppServerInboundFrame.ConversationMessagesListResponse(
            requestId = "request", success = true, messages = kotlinx.serialization.json.JsonArray(listOf(stored)),
        )
        val handoff = assertNotNull(LiveContextPreparation(request, { true }).prepare { response.messages })
        val evidence = Json.parseToJsonElement(handoff.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
        assertTrue(evidence.contains("can we please implement?"))
        assertFalse(evidence.contains("system-reminder"))
        val root = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
            .first { java.io.File(it, "docs/reference/contracts/voice-live-context").isDirectory }
        val fixture = java.io.File(root, "docs/reference/contracts/voice-live-context/fixtures/captured-turn.json")
        assertEquals(fixture.readText().trim(), handoff.frame())
    }

    @Test fun remindersNeverDisplaceConversationAndBothRolesAreSelected() = runTest {
        val evidence = conversationEvidence(
            "The answer is blue.", "<environment_context>${"noise".repeat(1000)}</environment_context>What color?",
        )
        assertTrue(evidence.contains("What color?"))
        assertTrue(evidence.contains("The answer is blue."))
        assertFalse(evidence.contains("noise"))
    }

    @Test fun longRecentTurnLeavesRoomForEarlierSpeaker() = runTest {
        val evidence = conversationEvidence("x".repeat(3000), "Please continue.")
        assertTrue(evidence.contains("assistant [a]"))
        assertFalse(evidence.contains("user [u]"))
        assertTrue(evidence.encodeToByteArray().size <= 1024)
    }

    @Test fun fittingEightTurnsRetainEveryByte() {
        val spans = (0 until 8).map { index ->
            TranscriptSpan(
                if (index % 2 == 0) TranscriptRole.User else TranscriptRole.Assistant,
                MessageId("$index".repeat(40)),
                if (index == 7) "N".repeat(200) else "ok",
            )
        }
        val complete = spans.joinToString("\n", transform = TranscriptSpan::render)
        assertEquals(649, complete.encodeToByteArray().size)
        assertEquals(complete, keywordEvidence(spans))
    }

    @Test fun oversizedEvidenceKeepsNewestTurnBeforeOlderTurns() {
        val spans = listOf(
            TranscriptSpan(TranscriptRole.User, MessageId("old"), "old".repeat(500)),
            TranscriptSpan(TranscriptRole.Assistant, MessageId("new"), "new".repeat(150)),
        )
        val evidence = assertNotNull(keywordEvidence(spans))
        assertTrue(evidence.contains(spans.last().render()))
        assertFalse(evidence.contains(spans.first().render()))
        assertTrue(evidence.encodeToByteArray().size <= 1024)
    }

    private suspend fun conversationEvidence(assistant: String, user: String): String {
        val fixture = Json.parseToJsonElement(
            """[{"id":"a","role":"assistant","content":${kotlinx.serialization.json.JsonPrimitive(assistant)}},
                {"id":"u","role":"user","content":${kotlinx.serialization.json.JsonPrimitive(user)}}]""",
        ).jsonArray
        val context = assertNotNull(LiveContextPreparation(request, { true }).prepare { fixture })
        return Json.parseToJsonElement(context.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
    }

    @Test fun longUnicodeTurnKeepsBeginningAndEndWithinWireBudget() = runTest {
        val text = "START" + "\uD83C\uDF0D".repeat(1000) + "FINISH"
        val row = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive("long"))
            put("role", kotlinx.serialization.json.JsonPrimitive("user"))
            put("content", kotlinx.serialization.json.JsonPrimitive(text))
        }
        val result = assertNotNull(LiveContextPreparation(request, { true }).prepare {
            kotlinx.serialization.json.JsonArray(listOf(row))
        })
        val evidence = Json.parseToJsonElement(result.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
        assertTrue(evidence.contains("START"))
        assertTrue(evidence.contains("FINISH"))
        assertTrue(evidence.encodeToByteArray().size <= 1024)
    }

    @Test fun relayWaitsForLatePreparationBeforeTakingContext() = runTest {
        val slot = LiveContextSlot()
        val relay = async { slot.take() }
        val preparation = async {
            delay(200)
            val prepared = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
            slot.publish(prepared)
            prepared
        }
        kotlinx.coroutines.yield()
        assertFalse(relay.isCompleted)
        assertEquals(LiveContextResult.Ready(preparation.await()), relay.await())
    }

    @Test fun unavailableContextEmitsDedicatedError() {
        val frame = Json.parseToJsonElement(liveContextFailureFrame()).jsonObject
        assertEquals("error", frame.getValue("type").jsonPrimitive.content)
        assertEquals("voice.context_unavailable", frame.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
    }

    @Test fun contextDeadlineDiscardsLatePublication() = runTest {
        val slot = LiveContextSlot()
        val prepared = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
        assertEquals(LiveContextResult.Unavailable("preparation_timeout"), slot.take())
        assertFalse(slot.publish(prepared))
    }

    @Test fun cancelledCallCannotPublishContext() = runTest {
        val slot = LiveContextSlot()
        val prepared = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
        val relay = async { slot.take() }
        kotlinx.coroutines.yield()
        slot.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { relay.await() }
        assertFalse(slot.publish(prepared))
    }

    @Test fun emptyAndRevokedPreparationAreReported() = runTest {
        val empty = LiveContextSlot()
        empty.publish(null)
        assertEquals(LiveContextResult.Unavailable("preparation_failed"), empty.take())
        var allowed = true
        val prepared = assertNotNull(LiveContextPreparation(request, { allowed }).prepare { rows })
        val revoked = LiveContextSlot()
        revoked.publish(prepared)
        allowed = false
        assertEquals(LiveContextResult.Unavailable("expired_or_revoked"), revoked.take())
    }

    @Test fun preservesSpeakerAndOrder() = runTest {
        val context = assertNotNull(LiveContextPreparation(request, { request.mayRead(allowed) }).prepare { rows })
        val frame = Json.parseToJsonElement(context.frame()).jsonObject
        val text = frame.getValue("evidence").jsonPrimitive.content
        assertTrue(text.indexOf("user [u]") < text.indexOf("assistant [a]"))
        assertTrue(text.indexOf("Linux") < text.indexOf("Windows"))
        assertEquals("call:agent:chat:${frame.getValue("revision").jsonPrimitive.content}", context.binding)
    }

    @Test fun deniedScopeNeverReadsRows() = runTest {
        val denied = listOf(
            allowed.copy(authenticated = false),
            allowed.copy(authorizedConversationIds = setOf("other-chat")),
            allowed.copy(authorizedAgentIds = setOf("other-agent")),
            allowed.copy(grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_SEND)),
        )
        for (context in denied) {
            assertNull(LiveContextPreparation(request, { request.mayRead(context) }).prepare { error("rows must not be read") })
        }
    }

    @Test fun revocationDuringReadPreventsAnotherReadOrAFrame() = runTest {
        var canRead = true
        var readCount = 0
        val result = LiveContextPreparation(request, { canRead }).prepare {
            readCount++
            delay(1)
            canRead = false
            rows
        }
        assertNull(result)
        assertEquals(1, readCount)
    }

    @Test fun preparedFrameRequiresCurrentAuthorizationAndFreshness() = runTest {
        val clock = TestTimeSource()
        var canRead = true
        val handoff = assertNotNull(LiveContextPreparation(request, { canRead }, clock).prepare { rows })
        assertTrue(handoff.canRelease())
        canRead = false
        assertFalse(handoff.canRelease())
        canRead = true
        clock += 1.seconds
        assertFalse(handoff.canRelease())
    }

    @Test fun omitsChangedOrSlowSnapshot() = runTest {
        var count = 0
        assertNull(LiveContextPreparation(request, { true }).prepare { if (++count == 1) rows else null })
        assertNull(LiveContextPreparation(request, { true }).prepare { delay(2_000); rows })
    }

    @Test fun typedSelectionBeatsKeywordOnSyntheticUnnumberedOptions() = runTest {
        val fixture = Json.parseToJsonElement(
            """[{"id":"noise","role":"assistant","content":"Unrelated weather aside"},
                {"id":"choice","role":"user","content":"Defer Copper; keep Indigo first."},
                {"id":"options","role":"assistant","content":"First: Indigo; second: Copper."}]""",
        ).jsonArray
        var calls = 0
        val fake = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                calls++
                assertEquals(3, request.questions.size)
                assertTrue(request.questions[0].instructions.contains("never evidence of user approval"))
                assertTrue(request.questions[1].instructions.contains("user explicitly chose"))
                return VoiceJudgement.Answered(mapOf(
                    "retain_0" to VoiceProbability(0.95),
                    "retain_1" to VoiceProbability(0.9),
                    "retain_2" to VoiceProbability(0.1),
                ))
            }
        }
        assertNotNull(LiveContextPreparation(request, { true }).prepare { fixture })
        val prepared = LiveContextPreparation(request, { true })
        val result = assertNotNull(prepared.prepare(fake.evidenceSelection(request.agent)) { fixture })
        val evidence = Json.parseToJsonElement(result.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
        assertEquals(
            "assistant [options]: \"First: Indigo; second: Copper.\"\nuser [choice]: \"Defer Copper; keep Indigo first.\"",
            evidence,
        )
        assertTrue(evidence.encodeToByteArray().size <= 1024)
        assertEquals(1, calls)
        var reads = 0
        assertNull(prepared.prepare(fake.evidenceSelection(request.agent)) { if (++reads == 1) fixture else rows })
    }

    @Test fun slowDecisionFallsBackToKeyword() = runTest {
        val slow = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                delay(2_000)
                return VoiceJudgement.Unavailable
            }
        }
        val baseline = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
        val prepared = LiveContextPreparation(request, { true }).prepare(slow.evidenceSelection(request.agent)) { rows }
        assertEquals(baseline.frame(), prepared?.frame())
    }

    @Test fun revocationAfterRowsPreventsJevAndRevocationDuringJevPreventsRelease() = runTest {
        var grants = allowed
        var judgements = 0
        val model = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                judgements++
                delay(1)
                grants = allowed.copy(authorizedConversationIds = setOf("other-chat"))
                return VoiceJudgement.Answered(request.questions.associate { it.id to VoiceProbability(0.95) })
            }
        }
        val prepared = LiveContextPreparation(request, { request.mayRead(grants) })
        assertNull(prepared.prepare(model.evidenceSelection(request.agent)) {
            grants = allowed.copy(grantedCapabilities = emptySet())
            rows
        })
        assertEquals(0, judgements)

        grants = allowed
        var reads = 0
        assertNull(prepared.prepare(model.evidenceSelection(request.agent)) { reads++; rows })
        assertEquals(1, judgements)
        assertEquals(1, reads)
    }
}
