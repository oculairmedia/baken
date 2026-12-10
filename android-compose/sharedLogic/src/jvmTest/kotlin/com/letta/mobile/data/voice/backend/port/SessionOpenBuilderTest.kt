package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.wire.AgentIdentity
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventShapes
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.CallBinding
import com.letta.mobile.data.voice.backend.wire.PersonaPayload
import com.letta.mobile.data.voice.backend.wire.ToolOffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

/** `session.open` is assembled against the manifest, and carries exactly the fields the contract allows. */
class SessionOpenBuilderTest {
    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()
    private val cascade = BackendFixtures.load("handshake-cascade.json").manifest()

    private fun request(opening: String? = null, tools: List<ToolOffer> = emptyList()) = SessionOpen(
        CallBinding("call-1", "agent-1", "conv-1", "r1"), AgentIdentity("agent-1", "Juniper"),
        PersonaPayload("Speak briefly.", false), null, opening, tools,
    )

    private val tool = ToolOffer("delegate_to_chat", "Hand off.", JsonObject(emptyMap()))

    @Test
    fun theOpenNamesTheManifestsRevisionAndModesAndOnlyOfferedExtensions() {
        val request = request(opening = "hi", tools = listOf(tool))
        val extensions = HostExtensions.negotiate(personaplex, request)
        val open = SessionOpenBuilder(personaplex, extensions).build(request)
        assertEquals(personaplex.revision, open.manifestRevision)
        assertEquals(personaplex.turnTaking, open.turnTaking)
        assertEquals(personaplex.bargeIn, open.bargeIn)
        assertTrue(extensions.all { personaplex.extensions.offers(it) })
        assertTrue("tools" in extensions && "playback_feedback" in extensions)
        assertEquals(listOf(tool), open.tools)
        val shape = BackendEventShapes.byType.getValue(open.type)
        val fields = BackendFixtures.encode(open).let { (it as JsonObject).keys } - "type"
        assertTrue(shape.required.all { it in fields } && (fields - shape.required - shape.optional).isEmpty(), "$fields")
    }

    @Test
    fun aCallWithNoToolsNamesNoToolsExtension() {
        assertTrue("tools" !in HostExtensions.negotiate(personaplex, request()))
    }

    @Test
    fun aPluginTheHostCannotServeOrACallWithoutAPersonaIsRefusedWithATypedCode() {
        // The cascade offers only pcm16: the host will not resample, so it is refused for its audio before anything else.
        assertEquals(
            BackendErrorCode.UNSUPPORTED_AUDIO_FORMAT,
            assertFailsWith<BackendFailure> { SessionOpenBuilder(cascade, emptySet()).build(request()) }.code,
        )
        // A plugin that wants the host to decide turns is refused: the host has no voice activity detector of its own.
        val hostVad = personaplex.copy(turnTaking = com.letta.mobile.data.voice.backend.manifest.TurnTaking.HOST_VAD)
        assertEquals(
            BackendErrorCode.CAPABILITY_NOT_SUPPORTED,
            assertFailsWith<BackendFailure> { SessionOpenBuilder(hostVad, emptySet()).build(request()) }.code,
        )
        val personaless = SessionOpen(request().binding, request().agent, null, null, null, emptyList())
        assertEquals(
            BackendErrorCode.INVALID_SESSION_OPEN,
            assertFailsWith<BackendFailure> { SessionOpenBuilder(personaplex, emptySet()).build(personaless) }.code,
        )
    }

    @Test
    fun extensionEventsAreGatedByWhatTheCallNamed() {
        val progress = BackendEvent(type = BackendEventType.TOOL_RESULT)
        assertTrue(HostExtensions.allows(setOf("tools"), progress))
        assertTrue(!HostExtensions.allows(emptySet(), progress))
        val audio = BackendEvent(type = BackendEventType.AUDIO_IN)
        assertTrue(HostExtensions.allows(emptySet(), audio), "core events need no extension")
    }
}
