package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import ca.oculair.baken.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceGrantsReader
import ca.oculair.baken.data.voice.host.HostVoiceGrants
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceSetupState
import ca.oculair.baken.data.controller.node.iroh.voice.StoredVoiceSetup
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.InMemoryVoiceConversations
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.voice.host.v2.HostVoiceV2Settings
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceSettingsRevision
import ca.oculair.baken.data.controller.node.iroh.stream.AdminRpcStreamedCall
import ca.oculair.baken.data.controller.node.iroh.stream.AdminRpcStreamOutcome
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class VoiceTurnRouterSpec : FunSpec({
    test("turn.start triages transcript and turn.rejoin only replays later events") {
        runTest {
            val router = AdminRpcRouter()
            val devices = ActiveVoiceDevices().also { it.select("peer", false) }
            val decision = object : VoiceDecisionModel {
                override suspend fun judge(request: ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest): VoiceJudgement {
                    request.utterance.value shouldBe "background speech"
                    request.audio shouldBe null
                    return VoiceJudgement.Answered(mapOf("addressed" to VoiceProbability(0.1)))
                }
            }
            VoiceTurnCoordinator(
                devices, backgroundScope, InMemoryVoiceConversations(),
                VoiceTurns { _, _, _, _ -> error("ignored text must not reach the agent") },
                { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) },
                VoiceGrantsReader(InMemoryVoiceSetupPersistence(
                    VoiceSetupState(
                        setup = StoredVoiceSetup(
                            "https://speech.example", grants = HostVoiceGrants(audioForTranscription = true),
                        ),
                    ),
                )), AtomicBoolean(), decision,
            ).register(router)
            val events = mutableListOf<JsonObject>()
            suspend fun stream(method: String, payload: JsonObject): AdminRpcStreamOutcome {
                val context = AdminRpcRequestContext(
                    authenticated = true, authenticatedEndpointId = "peer", pairedDevice = true,
                    grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_SEND),
                )
                val invocation = AdminRpcInvocation("test", method, payload, context)
                return requireNotNull(router.streamedHandler(invocation)).serve(object : AdminRpcStreamedCall {
                    override val authenticatedEndpointId = "peer"
                    override val grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_SEND)
                    override val pairedDevice = true
                    override val requestId = "test"
                    override val params = payload
                    override suspend fun emit(event: JsonObject) { events += event }
                })
            }
            val start = stream(HostVoiceV2Wire.TURN_START, buildJsonObject {
                put("turn_id", "voice-test")
                putJsonObject("target") { put("agent_id", "agent-test") }
                putJsonObject("input") { put("kind", "text"); put("text", "background speech") }
            })
            (start as AdminRpcStreamOutcome.Success).result.toString().contains("ignored") shouldBe true
            events.map { it["event"] } shouldBe listOf(JsonPrimitive("accepted"), JsonPrimitive("decision"))
            events.clear()
            stream(HostVoiceV2Wire.TURN_REJOIN, buildJsonObject {
                put("turn_id", "voice-test"); put("after_seq", 0)
            }) shouldBe start
            events.single()["route"] shouldBe JsonPrimitive("ignore")
        }
    }
})
