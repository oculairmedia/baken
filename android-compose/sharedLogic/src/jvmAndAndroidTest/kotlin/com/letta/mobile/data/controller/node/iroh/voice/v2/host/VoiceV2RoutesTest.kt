package com.letta.mobile.data.controller.node.iroh.voice.v2.host

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamOutcome
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedCall
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageRoute
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.InMemoryActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.EmptyWakeCatalog
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.InMemoryVoiceSettingsPersistence
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.PersistentVoiceSettingsStore
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.InMemoryVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.turn.HostTurnItem
import com.letta.mobile.data.voice.host.client.turn.HostTurnRequest
import com.letta.mobile.data.voice.host.client.turn.HostTurnTarget
import com.letta.mobile.data.voice.host.client.turn.TurnEnd
import com.letta.mobile.data.voice.host.client.turn.V2HostTurnLink
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The v2 host routes: what they register and advertise, and a turn as the client's own link reads it. */
internal class VoiceV2RoutesTest : FunSpec({
    val agent = AgentId("agent-a")

    fun service(
        settings: PersistentVoiceSettingsStore,
        route: TriageRoute?,
        reply: List<String>,
    ) = VoiceTurnService(
        settings = settings,
        devices = InMemoryActiveVoiceDevices(),
        conversations = InMemoryVoiceConversations(),
        turns = object : VoiceTurns {
            override fun submit(agent: AgentId, conversation: ConversationId, id: VoiceTurnId, text: String): Flow<VoiceReply> = flow {
                reply.forEach { emit(VoiceReply.Text(it)) }
                emit(VoiceReply.Finished(failed = false))
            }
        },
        triage = TurnTriage { route },
        speech = TurnSpeech { flowOf(PcmChunk(ShortArray(480) { 1 }, PcmFormat(24_000, 1))) },
    )

    fun store() = PersistentVoiceSettingsStore(InMemoryVoiceSettingsPersistence(), EmptyWakeCatalog)

    test("registers every v2 method, streams the three streamed ones, advertises voice_endpoint_v2") {
        val router = AdminRpcRouter()
        val settings = store()
        VoiceV2Routes(settings, EmptyWakeCatalog, InMemoryActiveVoiceDevices(), service(settings, null, emptyList())).register(router)
        router.registeredMethods shouldBe HostVoiceV2Wire.METHODS
        router.featureCapabilities shouldBe setOf(HostVoiceV2Wire.CAPABILITY)
        val streamed = router.registeredMethods.filter { router.streamedHandler(AdminRpcInvocation("r", it, null)) != null }
        streamed.toSet() shouldBe setOf(HostVoiceV2Wire.WAKE_ASSET, HostVoiceV2Wire.TURN_START, HostVoiceV2Wire.TURN_REJOIN)
    }

    test("the capability matrix classifies v2 as the contract says") {
        val chatRead = setOf(HostVoiceV2Wire.SETTINGS_GET, HostVoiceV2Wire.WAKE_CATALOG, HostVoiceV2Wire.WAKE_ASSET, HostVoiceV2Wire.DEVICE_STATE, HostVoiceV2Wire.LIVE_STATE)
        val admin = setOf(HostVoiceV2Wire.SETTINGS_SET)
        HostVoiceV2Wire.METHODS.associateWith(IrohPeerCapabilities::forAdminMethod) shouldBe HostVoiceV2Wire.METHODS.associateWith {
            when (it) {
                in chatRead -> IrohPeerCapabilities.CHAT_READ
                in admin -> IrohPeerCapabilities.ADMIN_FULL
                else -> IrohPeerCapabilities.CHAT_SEND
            }
        }
    }

    test("settings.set then settings.get round-trips the primary agent") {
        runBlocking {
            val router = AdminRpcRouter()
            val settings = store()
            VoiceV2Routes(settings, EmptyWakeCatalog, InMemoryActiveVoiceDevices(), service(settings, null, emptyList())).register(router)
            val set = router.dispatch(AdminRpcInvocation("1", HostVoiceV2Wire.SETTINGS_SET, buildJsonObject { put("contract_version", 2); put("primary_agent_id", "agent-a") }))
            Json.parseToJsonElement(set).jsonObject["success"]?.jsonPrimitive?.content shouldBe "true"
            val got = Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("2", HostVoiceV2Wire.SETTINGS_GET, null))).jsonObject
            got["result"]!!.jsonObject["primary_agent_id"]!!.jsonPrimitive.content shouldBe "agent-a"
            got["result"]!!.jsonObject["live"]!!.jsonObject["available"]!!.jsonPrimitive.content shouldBe "false"
        }
    }

    test("a turn for the primary agent reads, through the client's own link, as accepted, decision, sentences with speech, answered") {
        runBlocking {
            val settings = store().also { it.write(HostVoiceV2SettingsWrite(primaryAgentId = agent)) }
            val turns = service(settings, TriageRoute.DIRECT, listOf("Today you have two ", "meetings. The first is at ten."))
            val link = V2HostTurnLink(ServiceLink(turns))
            val items = link.startTurn(HostTurnRequest(VoiceTurnRef("voice-1"), VoiceText("what's on today"), HostTurnTarget.Primary)).toList()
            items.first().shouldBeInstanceOf<HostTurnItem.Accepted>().agent.value shouldBe "agent-a"
            items.filterIsInstance<HostTurnItem.ReplyText>().map { it.text.value } shouldContainExactly
                listOf("Today you have two meetings.", "The first is at ten.")
            items.filterIsInstance<HostTurnItem.Speech>().map { it.segment } shouldContainExactly listOf(0, 1)
            items.last().shouldBeInstanceOf<HostTurnItem.Done>().end shouldBe TurnEnd.ANSWERED
        }
    }

    test("an ignored turn ends with no reply and outcome ignored") {
        runBlocking {
            val settings = store().also { it.write(HostVoiceV2SettingsWrite(primaryAgentId = agent)) }
            val link = V2HostTurnLink(ServiceLink(service(settings, TriageRoute.IGNORE, listOf("never said"))))
            val items = link.startTurn(HostTurnRequest(VoiceTurnRef("voice-2"), VoiceText("talking to someone else"))).toList()
            items.filterIsInstance<HostTurnItem.ReplyText>() shouldBe emptyList()
            items.last().shouldBeInstanceOf<HostTurnItem.Done>().end shouldBe TurnEnd.IGNORED
        }
    }

    test("no primary agent and no target is voice.v2.no_target") {
        runBlocking {
            val link = V2HostTurnLink(ServiceLink(service(store(), TriageRoute.DIRECT, listOf("x"))))
            val failure = runCatching { link.startTurn(HostTurnRequest(VoiceTurnRef("voice-3"), VoiceText("hi"))).toList() }.exceptionOrNull()
            failure.shouldBeInstanceOf<com.letta.mobile.data.voice.host.client.turn.HostTurnException>().code shouldBe
                com.letta.mobile.data.voice.VoiceErrorCode.UNAVAILABLE
        }
    }

    test("sentences split on sentence ends and line breaks, never inside a short abbreviation") {
        val splitter = SentenceSplitter()
        (splitter.add("Sure. ") + splitter.add("This one is longer. And then\nmore")).shouldContainExactly("Sure. This one is longer.", "And then")
        splitter.rest() shouldBe "more"
    }
})

/** A host connection whose `voice.v2.turn.start` stream is [service], framed as the stream server frames it. */
private class ServiceLink(private val service: VoiceTurnService) : HostVoiceLink {
    override val hostCapabilities: Set<String> = setOf(HostVoiceV2Wire.CAPABILITY)

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply = HostVoiceReply(success = true, result = JsonObject(emptyMap()))

    override fun stream(method: String, params: JsonObject): Flow<JsonObject> = channelFlow {
        var seq = 0
        val call = object : AdminRpcStreamedCall {
            override val requestId: String = "r1"
            override val params: JsonObject = params
            override val context: AdminRpcRequestContext = AdminRpcRequestContext(authenticated = true, authenticatedEndpointId = "peer-1")
            override suspend fun emit(event: JsonObject) {
                send(buildJsonObject {
                    put("type", "admin_rpc_stream")
                    put("request_id", requestId)
                    put("seq", seq++)
                    event.forEach { (key, value) -> put(key, value) }
                })
            }
        }
        val outcome = try {
            val request = VoiceV2Routes.decode(com.letta.mobile.data.voice.host.v2.turn.TurnStartRequest.serializer(), params)
            AdminRpcStreamOutcome.Success(service.run(VoiceV2Routes.peerOf(call.context), request, call::emit))
        } catch (refusal: com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal) {
            AdminRpcStreamOutcome.Failure(refusal.code.wire)
        }
        send(buildJsonObject {
            put("type", "admin_rpc_response")
            put("request_id", "r1")
            when (outcome) {
                is AdminRpcStreamOutcome.Success -> { put("success", true); put("result", outcome.result) }
                is AdminRpcStreamOutcome.Failure -> { put("success", false); put("error", outcome.error) }
            }
        })
    }
}
