package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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
        val response = ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.ConversationMessagesListResponse(
            requestId = "request", success = true, messages = kotlinx.serialization.json.JsonArray(listOf(stored)),
        )
        val handoff = assertNotNull(LiveContextPreparation(request, { true }).prepare { response.messages })
        val evidence = Json.parseToJsonElement(handoff.frame()).jsonObject.getValue("evidence").jsonPrimitive.content
        assertEquals("User: can we please implement?", evidence)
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

    @Test fun longRecentTurnStillLeavesRoomForTheEarlierSpeaker() = runTest {
        val evidence = conversationEvidence("x ".repeat(3000), "Please continue.")
        assertTrue(evidence.contains("Assistant: "))
        assertTrue(evidence.contains("User: Please continue."))
        assertTrue(estimateTokens(evidence) <= HandoffBudget.DEFAULT.evidence.count)
    }


    // The three tests below keep the names of the earlier byte-budget tests they replace, so each behaviour stays covered
    // under the token budget: what fits is kept whole, the newest turn outranks older ones when they cannot all fit, and the
    // earlier speaker keeps a place beside a very long recent turn.

    @Test fun fittingEightTurnsRetainEveryByte() {
        // Eight substantial turns that fit the evidence budget are all kept, byte for byte, with no summary.
        val spans = (0 until 8).map { index ->
            TranscriptSpan(
                if (index % 2 == 0) TranscriptRole.User else TranscriptRole.Assistant,
                MessageId("$index".repeat(40)),
                if (index == 7) "N".repeat(20) else "Turn $index with real words in it",
            )
        }
        val complete = spans.joinToString("\n", transform = TranscriptSpan::render)
        assertTrue(Tokens.of(complete) <= HandoffBudget.DEFAULT.evidence, "the premise: all eight turns fit the evidence budget")
        val handoff = composeHandoff(LiveTranscript(spans), null)
        assertEquals(complete, handoff.evidence, "everything that fits the budget is retained unchanged")
        assertNull(handoff.summary, "nothing was left out, so there is nothing to summarise")
    }

    @Test fun olderAcknowledgementsAreSkippedButTheNewestFourAreAlwaysKept() {
        val spans = (0 until 8).map { index ->
            val role = if (index % 2 == 0) TranscriptRole.User else TranscriptRole.Assistant
            TranscriptSpan(role, MessageId("m$index"), "ok")
        }
        val evidence = assertNotNull(composeHandoff(LiveTranscript(spans), null).evidence)
        assertEquals(4, evidence.lines().size, "an old 'ok' says nothing, the newest four turns are quoted regardless: $evidence")
    }

    @Test fun oversizedEvidenceKeepsNewestTurnBeforeOlderTurns() {
        val spans = listOf(
            TranscriptSpan(TranscriptRole.User, MessageId("old"), "old ".repeat(500)),
            TranscriptSpan(TranscriptRole.Assistant, MessageId("new"), "new ".repeat(150)),
        )
        val evidence = assertNotNull(composeHandoff(LiveTranscript(spans), null).evidence)
        assertTrue(Tokens.of(evidence) <= HandoffBudget.DEFAULT.evidence, "held to the evidence share")
        assertTrue(evidence.lines().last().startsWith("Assistant: new"), "the newest turn is last and present: $evidence")
        val newestShare = evidence.lines().last().length
        val olderShare = evidence.lines().first().length
        assertTrue(newestShare >= olderShare * 3 / 4, "the newest turn is not squeezed below the older one ($newestShare vs $olderShare)")
        val tight = composeHandoff(LiveTranscript(spans), null, HandoffBudget.of(60)!!).evidence.orEmpty()
        assertTrue(tight.lines().last().startsWith("Assistant: new"), "on a small budget the newest turn still wins: $tight")
    }

    @Test fun longRecentTurnLeavesRoomForEarlierSpeaker() = runTest {
        val evidence = conversationEvidence("x ".repeat(3000), "Please continue.")
        assertTrue(evidence.contains("Assistant: "), "the earlier speaker is still there")
        assertTrue(evidence.contains("User: Please continue."))
        assertTrue(Tokens.of(evidence) <= HandoffBudget.DEFAULT.evidence)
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
        assertTrue(estimateTokens(evidence) <= HandoffBudget.DEFAULT.evidence.count)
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
        assertTrue(LiveContextResult.Unavailable("preparation_failed").degradable)
        assertFalse(LiveContextResult.Unavailable("expired_or_revoked").degradable)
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
        assertTrue(text.indexOf("User:") < text.indexOf("Assistant:"))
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

    @Test fun preparedChatOutlastsASlowConnectionButNotARevocation() = runTest {
        val clock = TestTimeSource()
        var canRead = true
        val handoff = assertNotNull(LiveContextPreparation(request, { canRead }, clock).prepare { rows })
        assertTrue(handoff.canRelease())
        canRead = false
        assertFalse(handoff.canRelease())
        canRead = true
        clock += 21.seconds
        assertTrue(handoff.canRelease(), "a call that took its whole setup time to connect still knows the chat")
        canRead = false
        assertFalse(handoff.canRelease(), "a peer that lost access meanwhile is told nothing, however recent the read")
        canRead = true
        clock += 9.seconds
        assertFalse(handoff.canRelease())
    }

    @Test fun omitsUnreadableOrSlowSnapshot() = runTest {
        var count = 0
        assertNull(LiveContextPreparation(request, { true }).prepare { if (++count == 1) rows else null })
        assertNull(LiveContextPreparation(request, { true }).prepare { delay(2_000); rows })
    }

    @Test fun typedSelectionBeatsKeywordOnSyntheticUnnumberedOptions() = runTest {
        val filler = (0 until 14).map { index ->
            val role = if (index % 2 == 0) "assistant" else "user"
            """{"id":"f$index","role":"$role","content":"Small talk number $index about nothing much at all."}"""
        }.reversed()
        val fixture = Json.parseToJsonElement(
            "[" + (filler + """{"id":"choice","role":"user","content":"Defer Copper; keep Indigo first."}""").joinToString(",") + "]",
        ).jsonArray
        val fake = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                assertEquals(15, request.questions.size)
                assertTrue(request.questions[0].instructions.contains("user explicitly chose"))
                return VoiceJudgement.Answered(request.questions.associate {
                    it.id to VoiceProbability(if (it.id == "retain_0") 0.9 else 0.1)
                })
            }
        }
        val plain = assertNotNull(LiveContextPreparation(request, { true }).prepare { fixture })
        val withModel = assertNotNull(
            LiveContextPreparation(request, { true }).prepare(LiveSources({ fixture }, selection = fake.evidenceSelection(request.agent))),
        )
        fun evidenceOf(context: LiveContext) =
            Json.parseToJsonElement(context.frame()).jsonObject["evidence"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(evidenceOf(withModel).startsWith("User: Defer Copper; keep Indigo first."), evidenceOf(withModel))
        assertTrue(estimateTokens(evidenceOf(withModel)) <= HandoffBudget.DEFAULT.evidence.count)
        assertTrue(estimateTokens(evidenceOf(plain)) <= HandoffBudget.DEFAULT.evidence.count)
        var reads = 0
        val changing = LiveSources({ if (++reads == 1) fixture else rows }, selection = fake.evidenceSelection(request.agent))
        val changed = assertNotNull(LiveContextPreparation(request, { true }).prepare(changing))
        assertTrue("Windows" in evidenceOf(changed), evidenceOf(changed))
        assertFalse("Copper" in evidenceOf(changed), "the chat as it is now, not as it was first read")
        assertEquals(2, reads, "read once more, never in a loop")
    }

    @Test fun typedSelectionStillKeepsTheUnnumberedOptionsAndTheChoiceTogether() = runTest {
        // The original scenario of typedSelectionBeatsKeywordOnSyntheticUnnumberedOptions, under the token budget: the options
        // and the user's choice are both retained, with the judgment asked once, and not again for a chat that changed.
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
                    "retain_0" to VoiceProbability(0.95), "retain_1" to VoiceProbability(0.9), "retain_2" to VoiceProbability(0.1),
                ))
            }
        }
        val prepared = LiveContextPreparation(request, { true })
        val sources = LiveSources({ fixture }, selection = fake.evidenceSelection(request.agent))
        val evidence = Json.parseToJsonElement(assertNotNull(prepared.prepare(sources)).frame())
            .jsonObject.getValue("evidence").jsonPrimitive.content
        assertTrue(evidence.contains("User: Defer Copper; keep Indigo first."), evidence)
        assertTrue(evidence.contains("Assistant: First: Indigo; second: Copper."), evidence)
        // The fixture lists rows newest first, as the App Server does, so "options" is the OLDEST turn: quoted first, in chat order.
        assertTrue(evidence.indexOf("First: Indigo") < evidence.indexOf("Defer Copper"), "oldest first: $evidence")
        assertTrue(Tokens.of(evidence) <= HandoffBudget.DEFAULT.evidence)
        assertEquals(1, calls)
        var reads = 0
        val changing = LiveSources({ if (++reads == 1) fixture else rows }, selection = fake.evidenceSelection(request.agent))
        assertNotNull(prepared.prepare(changing))
        assertEquals(2, calls, "asked once per preparation, not again for the newer rows")
    }

    @Test fun slowDecisionFallsBackToKeyword() = runTest {
        val slow = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
                delay(2_000)
                return VoiceJudgement.Unavailable
            }
        }
        val baseline = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
        val slowSources = LiveSources({ rows }, selection = slow.evidenceSelection(request.agent))
        val prepared = LiveContextPreparation(request, { true }).prepare(slowSources)
        assertEquals(baseline.frame(), prepared?.frame())
    }

    @Test fun slowRefreshKeepsTheAuthorizedSnapshotWithinThePreparationDeadline() = runTest {
        val preparation = LiveContextPreparation(request, { true }, clock = testScheduler.timeSource)
        var reads = 0
        val result = assertNotNull(preparation.prepare(LiveSources(rows = {
            if (++reads == 1) delay(500) else delay(5_000)
            rows
        }), seedFollows = true))
        assertEquals(2, reads)
        assertTrue(testScheduler.currentTime < 900)
        val frame = Json.parseToJsonElement(result.frame()).jsonObject
        assertTrue(frame.getValue("evidence").jsonPrimitive.content.contains("No preference yet"))
        assertEquals("true", frame.getValue("seed_follows").jsonPrimitive.content)
        assertTrue(result.canRelease())
    }

    @Test fun missingInitialSnapshotIsBoundedAndRemainsDistinctFromAnEmptyChat() = runTest {
        val preparation = LiveContextPreparation(request, { true }, clock = testScheduler.timeSource)
        assertNull(preparation.prepare { delay(5_000); rows })
        assertEquals(900L, testScheduler.currentTime)
    }

    @Test fun optionalJudgmentLeavesRoomForTheInitialSnapshotButCannotBypassRevocation() = runTest {
        var allowed = true
        val preparation = LiveContextPreparation(request, { allowed }, clock = testScheduler.timeSource)
        val sources = LiveSources(
            rows = { delay(650); rows },
            selection = { _, _ -> delay(5_000); null },
        )
        val result = assertNotNull(preparation.prepare(sources))
        assertTrue(testScheduler.currentTime < 900)
        assertTrue(result.canRelease())
        allowed = false
        assertFalse(result.canRelease())
        assertFalse(result.stillAuthorized())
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
        val revokedWhileReading = LiveSources({
            grants = allowed.copy(grantedCapabilities = emptySet())
            rows
        }, selection = model.evidenceSelection(request.agent))
        assertNull(prepared.prepare(revokedWhileReading))
        assertEquals(0, judgements)

        grants = allowed
        var reads = 0
        assertNull(prepared.prepare(LiveSources({ reads++; rows }, selection = model.evidenceSelection(request.agent))))
        assertEquals(1, judgements)
        assertEquals(1, reads)
    }

    /**
     * Invariant ANSWERED_QUESTION_IS_NEVER_THE_LAST_TURN (letta-mobile-sxhpv): the recent turns a call is told never end on a user
     * turn the chat has moved past (anything after it: a reply, or a voice call). A question the chat has not answered yet, the
     * newest turn, still ends them. Checked over the shapes that broke it: a call after a typed question, the incident's
     * [question][answer][call]["Noted."][call], and a pending typed follow-up.
     */
    @Test fun recentTurnsNeverEndOnAUserQuestionTheChatAlreadyMovedPast() = runTest {
        val ask = "Can you tell me what's happening in Toronto this weekend?"
        val answer = "There is a jazz festival downtown."
        val call = journal("What about Georgetown?", "Georgetown has a jazz night.")
        val shapes = mapOf(
            listOf("user" to ask, "user" to call) to null,
            listOf("user" to ask, "assistant" to answer, "user" to call, "assistant" to "Noted.", "user" to call) to "Assistant: $answer",
            listOf("user" to ask, "assistant" to answer, "user" to call, "user" to "same with Vancouver") to "User: same with Vancouver",
        )
        for ((shape, last) in shapes) {
            val evidence = evidenceOf(shape)
            val turns = evidence?.lines().orEmpty()
            assertTrue(turns.none { "Georgetown" in it }, "no line of a past call is a turn: $turns")
            assertFalse(turns.lastOrNull() == "User: $ask", "the answered question is not the last turn: $turns")
            last?.let { assertEquals(it, turns.lastOrNull(), "$shape") }
        }
    }

    private fun journal(user: String, voice: String) = ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord(
        VoiceCallId("call-1"), 0, 60_000,
        listOf(
            ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(
                ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker.USER, 0, user,
            ),
            ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(
                ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker.VOICE, 1_000, voice,
            ),
        ),
    ).render()

    /** The evidence prepared for a chat of [turns], oldest first (sent newest first, as the App Server lists them). */
    private suspend fun evidenceOf(turns: List<Pair<String, String>>): String? {
        val rows = kotlinx.serialization.json.JsonArray(
            turns.mapIndexed { index, (role, text) ->
                kotlinx.serialization.json.buildJsonObject {
                    put("id", kotlinx.serialization.json.JsonPrimitive("r$index"))
                    put("role", kotlinx.serialization.json.JsonPrimitive(role))
                    put("content", kotlinx.serialization.json.JsonPrimitive(text))
                }
            }.asReversed(),
        )
        val context = assertNotNull(LiveContextPreparation(request, { true }).prepare { rows })
        return Json.parseToJsonElement(context.frame()).jsonObject["evidence"]?.jsonPrimitive?.content
    }
}
