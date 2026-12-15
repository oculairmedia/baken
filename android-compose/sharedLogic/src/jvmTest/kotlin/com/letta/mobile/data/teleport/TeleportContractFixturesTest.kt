package com.letta.mobile.data.teleport

import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The teleport-v1 contract (docs/reference/contracts/teleport-v1) against the code: the vendored upstream declarations
 * are the ones the spec records, every upstream discriminant has a fixture and a mapping row, every fixture frame fits
 * the interface it names in the vendored `.d.ts` and round-trips through the Kotlin models, the Baken entries agree with
 * the frames they carry, and the node's responder answers the Baken cases exactly as the fixtures say.
 */
class TeleportContractFixturesTest {
    private val declarations = DeclarationShapes.parse(
        TeleportContract.dir.resolve("upstream").listFiles()!!.filter { it.name.endsWith(".d.ts") }.map { it.readText() },
    )

    @Test
    fun theVendoredDeclarationsAreTheOnesTheSpecRecords() {
        val recorded = Regex("""\| `upstream/([\w.-]+\.d\.ts)` \| `([0-9a-f]{64})` \|""").findAll(TeleportContract.spec)
            .associate { it.groupValues[1] to it.groupValues[2] }
        val vendored = TeleportContract.dir.resolve("upstream").listFiles()!!.filter { it.name.endsWith(".d.ts") }

        assertEquals(vendored.map { it.name }.toSet(), recorded.keys)
        vendored.forEach { file -> assertEquals(recorded[file.name], sha256(file.readBytes()), file.name) }
    }

    @Test
    fun everyUpstreamDiscriminantHasAFixtureAndAMappingRow() {
        val upstream = TeleportContract.dir.resolve("upstream/teleport-protocol.d.ts").readText()
        val discriminants = Regex("""(?:type|kind): "([a-z_]+)";""").findAll(upstream).map { it.groupValues[1] }.toSet()
        val mapping = TeleportContract.spec.substringAfter("## 5. ").substringBefore("## 6. ")

        assertEquals(TeleportFixture.UPSTREAM.map { it.fileName }.toSet(), discriminants)
        for (fixture in TeleportFixture.UPSTREAM) {
            assertEquals(fixture.fileName, TeleportContract.document(fixture).text("discriminant"), fixture.fileName)
            // The closing word boundary keeps `teleport_failed_ack` from standing in for `teleport_failed`.
            assertTrue(Regex("`${fixture.fileName}\\b").containsMatchIn(mapping), "section 5 maps ${fixture.fileName}")
        }
    }

    @Test
    fun everyFixtureFrameFitsTheInterfaceItNames() {
        for (fixture in TeleportFixture.UPSTREAM) {
            val document = TeleportContract.document(fixture)
            val declared = requireNotNull(document.text("upstream_interface"))
            val payloadPath = document.text("payload_path")
            for (case in TeleportContract.cases(fixture)) {
                val frame = case.getValue("frame").jsonObject
                val mismatches = if (payloadPath == null) {
                    declarations.mismatches(frame, declared)
                } else {
                    declarations.mismatches(frame, "InputCommand") +
                        declarations.mismatches(frame.getValue(payloadPath).jsonObject, declared)
                }
                assertEquals(emptyList(), mismatches, "${fixture.fileName}/${case.text("name")}")
            }
        }
    }

    @Test
    fun everyFixtureFrameRoundTripsThroughTheModels() {
        for (fixture in TeleportFixture.UPSTREAM) {
            val direction = Direction.of(TeleportContract.document(fixture))
            for (case in TeleportContract.cases(fixture)) {
                val frame = case.getValue("frame").jsonObject
                assertEquals(frame, roundTrip(direction, frame), "${fixture.fileName}/${case.text("name")}")
            }
        }
    }

    @Test
    fun theNodesAnswersAreTheBakenFixtureCases() = runTest {
        val unsupported = TeleportResponder(executor = null)
        val answered = TeleportFixture.UPSTREAM.flatMap { TeleportContract.cases(it) }
            .filter { requireNotNull(it.text("name")).startsWith("baken-") }

        assertEquals(
            setOf(TeleportCase.PROBE_UNSUPPORTED.caseName, TeleportCase.READY_REFUSED.caseName, TeleportCase.READY_BUSY.caseName),
            answered.map { it.text("name") }.toSet(),
        )
        for (case in answered) {
            val command = TeleportWire.decodeCommand(TeleportContract.answered(case).toString())
            val responder = if (case.text("name") == TeleportCase.READY_BUSY.caseName) {
                val executor = TeleportResponderTest.LedgerExecutor(command.runtime, TeleportGuarantees(true, true, true))
                executor.active.add(command.runtime.copy(conversationId = "another-conversation"))
                TeleportResponder(executor)
            } else {
                unsupported
            }
            assertEquals(case.getValue("frame"), TeleportWire.encodeFrame(responder.answer(command)!!), case.text("name"))
        }
        val failed = TeleportWire.decodeCommand(TeleportContract.frame(TeleportCase.FAILED_WITH_REQUEST_ID).toString())
        assertNull(unsupported.answer(failed), "a node with no executor knows no teleport, so nothing is acknowledged")
    }

    @Test
    fun theBundleManifestCarriesTheConversationItsClosureAndNothingElse() {
        val case = TeleportContract.case(TeleportCase.BUNDLE_SUBAGENT_TREE)
        val manifest = case.getValue("manifest").jsonObject
        val conversations = manifest.getValue("conversations").jsonArray.map { it.jsonObject }
        val maxDepth = manifest.getValue("closure").jsonObject.getValue("max_depth").jsonPrimitive.long
        val carried = conversations.map { it.text("conversation_id") }

        assertEquals(BUNDLE_FIELDS, manifest.keys)
        val roots = conversations.filter { it.text("depth") == "0" }.map { it.text("conversation_id") }
        assertEquals(listOf(manifest.text("conversation_id")), roots)
        conversations.filter { it.text("depth") != "0" }.forEach { child ->
            assertTrue(child.text("parent_conversation_id") in carried, "${child.text("conversation_id")} has its parent in the bundle")
            assertTrue(child.getValue("depth").jsonPrimitive.long <= maxDepth)
        }
        val left = case.getValue("source_conversations").jsonArray.map { it.jsonPrimitive.content } - manifest.text("conversation_id")
        assertTrue(left.isNotEmpty() && left.none { it in carried }, "the agent's other conversations stay out of the bundle (B-2)")
        val memfsFiles = manifest.getValue("memfs").jsonObject.getValue("files").jsonArray
        assertTrue(memfsFiles.all { SHA256.matches(requireNotNull(it.jsonObject.text("sha256"))) })
        manifest.getValue("related_agents").jsonArray.map { it.jsonObject }.forEach { related ->
            assertNotNull(
                related["log_seq"]?.jsonPrimitive?.longOrNull,
                "${related.text("agent_id")} names the seq its hashes are at (B-4)",
            )
        }
    }

    @Test
    fun aCommittedTeleportMovesOnlyTheTeleportedAgentsWriter() {
        val case = TeleportContract.case(TeleportCase.BUNDLE_SUBAGENT_TREE)
        val manifest = case.getValue("manifest").jsonObject
        val placement = case.getValue("placement").jsonObject
        val before = byAgent(placement.getValue("before"))
        val after = byAgent(placement.getValue("after"))
        val teleported = requireNotNull(manifest.text("agent_id"))
        val related = manifest.getValue("related_agents").jsonArray.map { requireNotNull(it.jsonObject.text("agent_id")) }.toSet()
        val target = TeleportContract.frame(TeleportCase.REQUEST_TO_NODE).getValue("target").jsonObject.text("device_id")

        assertEquals(related + teleported, before.keys)
        assertEquals(before.keys, after.keys)
        assertEquals(target, after.getValue(teleported).text("holder"))
        assertEquals(
            before.getValue(teleported).getValue("epoch_n").jsonPrimitive.long + 1,
            after.getValue(teleported).getValue("epoch_n").jsonPrimitive.long,
        )
        related.forEach { agent -> assertEquals(before.getValue(agent), after.getValue(agent), "$agent keeps its holder and epoch (B-7)") }
    }

    @Test
    fun theHandoffEntryCarriesTheBundleTheContinuationAndTheReplyUnchanged() {
        val case = TeleportContract.case(TeleportCase.HANDOFF_COMMITTED)
        val entry = case.getValue("entry").jsonObject
        val continued = entry.getValue("continue").jsonObject
        val ready = entry.getValue("ready").jsonObject
        val bundle = TeleportContract.case(TeleportCase.BUNDLE_SUBAGENT_TREE).getValue("manifest").jsonObject
        val request = TeleportContract.frame(TeleportCase.REQUEST_TO_NODE)

        assertEquals(HANDOFF_FIELDS, entry.keys)
        assertTrue("`teleport_handoff`**, log payload kind `${case.text("log_kind")}`" in TeleportContract.spec, "H-1 names the kind")
        assertEquals(bundle, entry.getValue("bundle"))
        assertEquals(TeleportContract.frame(TeleportCase.CONTINUE_WITH_CONTINUATION).getValue("payload"), continued)
        assertEquals(TeleportContract.frame(TeleportCase.READY_ACTIVE_TURN), ready)
        assertEquals(
            continued.getValue("continuation"),
            ready.getValue("continuation"),
            "the reply carries the continuation the target sends",
        )
        assertEquals(continued.getValue("client_preferences"), ready.getValue("client_preferences"))
        assertEquals(
            setOf(entry.text("teleport_id")),
            setOf(continued.text("teleport_id"), ready.text("teleport_id"), bundle.text("teleport_id"), request.text("teleport_id")),
        )
        assertEquals(request.getValue("target").jsonObject.text("device_id"), entry.text("target_device_id"))
        assertNotEquals(
            entry.text("target_device_id"),
            continued.getValue("source").jsonObject.text("device_id"),
            "the source is not the target",
        )
        assertEquals("true", ready.text("success"))
        assertEquals(emptyList(), declarations.mismatches(continued, "InputTeleportContinuePayload"))
        assertEquals(emptyList(), declarations.mismatches(ready, "TeleportReadyMessage"))
    }

    @Test
    fun anAbortedTeleportRecordsTheFailedReplyItsClientsReplayGet() {
        val case = TeleportContract.case(TeleportCase.HANDOFF_ABORTED)
        val entry = case.getValue("entry").jsonObject
        val ready = entry.getValue("ready").jsonObject

        assertEquals(ABORTED_FIELDS, entry.keys)
        assertTrue("`teleport_aborted`**, kind `${case.text("log_kind")}`" in TeleportContract.spec, "H-2 names the kind")
        assertEquals(entry.text("teleport_id"), ready.text("teleport_id"))
        assertEquals(entry.text("conversation_id"), ready.getValue("runtime").jsonObject.text("conversation_id"))
        assertEquals("false", ready.text("success"))
        assertNotNull(ready.text("error"))
        assertEquals(emptyList(), declarations.mismatches(ready, "TeleportReadyMessage"))
        assertEquals(ready, roundTrip(Direction.NODE_TO_CLIENT, ready), "the node relays the recorded reply unchanged")
    }

    private fun roundTrip(direction: Direction, frame: JsonObject): JsonElement = when (direction) {
        Direction.CLIENT_TO_NODE -> TeleportWire.json.encodeToJsonElement(
            TeleportCommand.serializer(),
            TeleportWire.json.decodeFromJsonElement(TeleportCommand.serializer(), frame),
        )
        Direction.NODE_TO_CLIENT -> TeleportWire.encodeFrame(TeleportWire.json.decodeFromJsonElement(TeleportMessage.serializer(), frame))
        // The target node sends teleport_continue to its own runtime with the App Server client's own input model.
        Direction.NODE_TO_OWN_RUNTIME -> AppServerProtocol.json.encodeToJsonElement(
            AppServerCommand.serializer(),
            AppServerProtocol.json.decodeFromJsonElement(AppServerCommand.serializer(), frame),
        )
    }

    private fun byAgent(records: JsonElement): Map<String?, JsonObject> =
        records.jsonArray.map { it.jsonObject }.associateBy { it.text("agent_id") }

    /** A fixture file's `direction`: who sends its frames to whom. */
    private enum class Direction(val wire: String) {
        CLIENT_TO_NODE("client_to_node"),
        NODE_TO_CLIENT("node_to_client"),
        NODE_TO_OWN_RUNTIME("node_to_own_runtime"),
        ;

        companion object {
            fun of(document: JsonObject): Direction = entries.single { it.wire == document.text("direction") }
        }
    }

    private companion object {
        val BUNDLE_FIELDS = setOf(
            "teleport_id", "agent_id", "conversation_id", "memfs", "conversations", "related_agents", "closure",
            "pending_approval_tool_call_ids",
        )
        val HANDOFF_FIELDS = setOf("teleport_id", "conversation_id", "target_device_id", "bundle", "continue", "ready")
        val ABORTED_FIELDS = setOf("teleport_id", "conversation_id", "ready")
        val SHA256 = Regex("[0-9a-f]{64}")

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The fields of the interfaces declared in the vendored `.d.ts` files, enough to check a JSON frame against one: each
 * field's optionality, its type text, and the fields of an inline object type.
 */
private class DeclarationShapes(private val interfaces: Map<String, Map<String, Field>>) {
    class Field(val optional: Boolean, val type: String, val inline: Map<String, Field>?)

    /** What keeps [json] from fitting interface [name]: missing required fields, undeclared ones, unfitting literals. */
    fun mismatches(json: JsonObject, name: String): List<String> {
        val fields = interfaces[name] ?: return listOf("no interface $name")
        return buildList { collect(json, fields, listOf(name), this) }
    }

    private fun collect(json: JsonObject, fields: Map<String, Field>, path: List<String>, into: MutableList<String>) {
        val at = path.joinToString(".")
        (fields.filterValues { !it.optional }.keys - json.keys).forEach { into += "$at lacks $it" }
        (json.keys - fields.keys).forEach { into += "$at has undeclared $it" }
        for ((key, value) in json) fields[key]?.let { collectValue(value, it, path + key, into) }
    }

    private fun collectValue(value: JsonElement, field: Field, path: List<String>, into: MutableList<String>) {
        val literals = Regex(""""([^"]+)"""").findAll(field.type).map { it.groupValues[1] }.toList()
        // Boolean literal types are not enforced: upstream itself sends `supported: false` (contract U-1, D-1).
        val enforced = literals.isNotEmpty() && LITERAL_UNION.matches(field.type.trim())
        val fits = value is JsonPrimitive && value.content in literals
        if (enforced && !fits) {
            into += "${path.joinToString(".")} is not ${field.type}"
        }
        if (value !is JsonObject) return
        val nested = field.inline ?: interfaces[field.type.substringBefore("<").trim()]
        if (nested != null) collect(value, nested, path, into)
    }

    companion object {
        private val INTERFACE = Regex("""export interface (\w+)(?:<[^{]*>)? \{\n(.*?)\n\}""", RegexOption.DOT_MATCHES_ALL)
        private val FIELD = Regex("""^(\s*)(\w+)(\?)?: (.*?);?$""")
        private val ALIAS = Regex("""export type (\w+) = (\w+)<[^;]*>;""")
        private val LITERAL_UNION = Regex("""^("[^"]+"\s*\|?\s*)+$""")

        /** Interfaces by name, plus each `export type X = Interface<...>` alias of one (`ConversationRuntimeScope`). */
        fun parse(sources: List<String>): DeclarationShapes {
            val interfaces = sources.flatMap { INTERFACE.findAll(it).toList() }
                .associate { it.groupValues[1] to fields(it.groupValues[2].lines(), 4) }
            val aliases = sources.flatMap { ALIAS.findAll(it).toList() }
                .mapNotNull { alias -> interfaces[alias.groupValues[2]]?.let { alias.groupValues[1] to it } }
            return DeclarationShapes(interfaces + aliases)
        }

        /** The fields at [indent] in [lines]; a field typed `{` collects the deeper lines up to its `};` as its inline shape. */
        private fun fields(lines: List<String>, indent: Int): Map<String, Field> {
            val result = linkedMapOf<String, Field>()
            var index = 0
            while (index < lines.size) {
                val match = FIELD.matchEntire(lines[index])
                index++
                if (match == null || match.groupValues[1].length != indent) continue
                val name = match.groupValues[2]
                val type = match.groupValues[4]
                val inline = if (type == "{") {
                    val body = lines.drop(index).takeWhile { it.trimEnd() != " ".repeat(indent) + "};" }
                    index += body.size + 1
                    fields(body, indent + 4)
                } else {
                    null
                }
                result[name] = Field(optional = match.groupValues[3] == "?", type = type, inline = inline)
            }
            return result
        }
    }
}
