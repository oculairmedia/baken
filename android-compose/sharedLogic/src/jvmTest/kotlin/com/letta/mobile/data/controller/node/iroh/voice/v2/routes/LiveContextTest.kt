package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveContextTest {
    private val rows = Json.parseToJsonElement(
        """[{"id":"a","role":"assistant","content":[{"type":"text","text":"1. Linux\n2. Windows"}]},
            {"id":"u","role":"user","content":[{"type":"text","text":"No preference yet"}]}]""",
    ).jsonArray

    @Test fun preservesSpeakerAndOrder() = runTest {
        val context = assertNotNull(prepareLiveContext("call", "agent", "chat") { rows })
        val frame = Json.parseToJsonElement(context.frame()).jsonObject
        val text = frame.getValue("evidence").jsonPrimitive.content
        assertTrue(text.indexOf("user [u]") < text.indexOf("assistant [a]"))
        assertTrue(text.indexOf("Linux") < text.indexOf("Windows"))
        assertEquals("call:agent:chat:${frame.getValue("revision").jsonPrimitive.content}", context.binding)
    }

    @Test fun omitsChangedOrSlowSnapshot() = runTest {
        var count = 0
        assertNull(prepareLiveContext("call", "agent", "chat") { if (++count == 1) rows else null })
        assertNull(prepareLiveContext("call", "agent", "chat") { delay(2_000); rows })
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
        assertNull(prepareLiveContext("call", "agent", "chat") { fixture })
        val result = assertNotNull(prepareLiveContext("call", "agent", "chat", fake) { fixture })
        val evidence = Json.parseToJsonElement(result.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
        assertEquals("assistant [options]: \"First: Indigo; second: Copper.\"\nuser [choice]: \"Defer Copper; keep Indigo first.\"", evidence)
        assertTrue(evidence.encodeToByteArray().size <= 1024)
        assertEquals(1, calls)
        var reads = 0
        assertNull(prepareLiveContext("call", "agent", "chat", fake) { if (++reads == 1) fixture else rows })
    }

    @Test fun slowDecisionFallsBackToKeyword() = runTest {
        val slow = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                delay(2_000)
                return VoiceJudgement.Unavailable
            }
        }
        val baseline = assertNotNull(prepareLiveContext("call", "agent", "chat") { rows })
        assertEquals(baseline.frame(), prepareLiveContext("call", "agent", "chat", slow) { rows }?.frame())
    }
}
