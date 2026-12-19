package ca.oculair.baken.data.serialization

import ca.oculair.baken.data.memory.MemoryChannelStatus
import ca.oculair.baken.data.memory.MemoryParityItem
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.swarm.AgentRef
import ca.oculair.baken.data.swarm.ClientMessageId
import ca.oculair.baken.data.swarm.ConversationTarget
import ca.oculair.baken.data.swarm.OutboxEntry
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * letta-mobile-j7trt: sealed subtypes without an explicit name were serialized under their fully qualified
 * class name, so moving the package would have changed the bytes they read and write. Their names are now
 * pinned to the original class names. Each fixture is what the old build wrote; it must still decode, and
 * encoding must write the same discriminator back.
 *
 * The old root is assembled at run time so the package-rename script, which rewrites package references,
 * leaves these fixtures exactly as the old build wrote them.
 */
class PinnedSerialNamesTest {
    @Test
    fun outboxEntriesWrittenUnderTheOldClassNamesStillRead() {
        val existing = """{"id":"swarm-1","agentRef":"pm","target":{"type":"${OLD_ROOT}.data.swarm.ConversationTarget.Existing",""" +
            """"id":"conversation-1"},"text":"hi","createdAtMs":1}"""
        val new = """{"id":"swarm-2","agentRef":"pm","target":{"type":"${OLD_ROOT}.data.swarm.ConversationTarget.New"},""" +
            """"text":"hi","createdAtMs":2}"""

        val decodedExisting = LettaJson.persisted.decodeFromString(OutboxEntry.serializer(), existing)
        val decodedNew = LettaJson.persisted.decodeFromString(OutboxEntry.serializer(), new)

        assertEquals(ConversationTarget.Existing(ConversationId("conversation-1")), decodedExisting.target)
        assertEquals(ConversationTarget.New, decodedNew.target)
        assertEquals(ClientMessageId("swarm-1"), decodedExisting.id)
        assertEquals(AgentRef("pm"), decodedNew.agentRef)
        assertEquals("$OLD_ROOT.data.swarm.ConversationTarget.Existing", targetType(decodedExisting))
        assertEquals("$OLD_ROOT.data.swarm.ConversationTarget.New", targetType(decodedNew))
    }

    @Test
    fun memoryParityItemsKeepTheirOriginalNames() {
        val channel = """{"type":"$OLD_ROOT.data.memory.MemoryParityItem.Channel","id":"c","title":"t","subtitle":"s",""" +
            """"detailText":"d","metadataLabels":[],"links":[],"status":"Idle"}"""
        val decoded = LettaJson.persisted.decodeFromString(MemoryParityItem.serializer(), channel)
        assertEquals(MemoryChannelStatus.Idle, (decoded as MemoryParityItem.Channel).status)

        val reencoded = LettaJson.persisted.encodeToString(MemoryParityItem.serializer(), decoded)
        assertEquals("$OLD_ROOT.data.memory.MemoryParityItem.Channel", discriminator(reencoded))
        assertEquals(decoded, LettaJson.persisted.decodeFromString(MemoryParityItem.serializer(), reencoded))
        // Skill has its own `type` property, so it is never encoded under the `type` discriminator; every
        // subtype's name is pinned regardless, because the sealed serializer is built from all of them.
        assertEquals(
            listOf("Channel", "MemoryBlock", "Schedule", "Skill").map { "$OLD_ROOT.data.memory.MemoryParityItem.$it" },
            listOf(
                MemoryParityItem.Channel.serializer(),
                MemoryParityItem.MemoryBlock.serializer(),
                MemoryParityItem.Schedule.serializer(),
                MemoryParityItem.Skill.serializer(),
            ).map { it.descriptor.serialName },
        )
    }

    @Test
    fun localOnlyInboundFramesKeepTheirOriginalNames() {
        // Unknown carries its own `type` property, so it is only ever constructed locally, never encoded;
        // its descriptor name is still part of the sealed serializer and is pinned with the rest.
        assertEquals(
            "$OLD_ROOT.data.transport.appserver.AppServerInboundFrame.Unknown",
            AppServerInboundFrame.Unknown.serializer().descriptor.serialName,
        )
        val raw = JsonObject(mapOf("type" to JsonPrimitive("future_frame")))
        val failure = AppServerInboundFrame.DecodeFailure(declaredType = "x", raw = raw, diagnostic = "bad")
        val json = AppServerProtocol.json.encodeToString(AppServerInboundFrame.serializer(), failure)
        assertEquals("$OLD_ROOT.data.transport.appserver.AppServerInboundFrame.DecodeFailure", discriminator(json))
        assertEquals(failure, AppServerProtocol.json.decodeFromString(AppServerInboundFrame.serializer(), json))
    }

    private fun targetType(entry: OutboxEntry): String =
        discriminator(LettaJson.persisted.encodeToString(OutboxEntry.serializer(), entry), "target")

    private fun discriminator(json: String, field: String? = null): String {
        val root = LettaJson.persisted.parseToJsonElement(json).jsonObject
        val holder = if (field == null) root else root.getValue(field).jsonObject
        return holder.getValue("type").jsonPrimitive.content
    }

    private companion object {
        /** The package root these names were first written under, kept out of reach of the rename script. */
        const val OLD_ROOT = "com.letta" + ".mobile"
    }
}
