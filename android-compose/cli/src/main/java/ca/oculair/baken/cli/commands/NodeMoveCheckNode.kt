package ca.oculair.baken.cli.commands.movecheck

import ca.oculair.baken.data.node.core.parsePeerAddress
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal class LiveMoveHost(
    private val dial: MoveDial,
    private val directory: File,
    private val modelLog: File,
    private val observer: File,
) : MoveHost {
    private val name = "move-check-" + UUID.randomUUID().toString()
    private var created: String? = null

    override suspend fun receipt(): MoveReceipt {
        val data = Json.parseToJsonElement(directory.resolve("receipt.json").readText()).jsonObject
        val id = data.text("node_id")
        check(parsePeerAddress(directory.resolve("core.peer").readText()).nodeId == id)
        val verified = dial.rpc("node.placement.get", buildJsonObject { put("agent_id", name) })
        check(verified.text("node_id") == id)
        val active = data.getValue("active").jsonObject.filterValues { grants ->
            grants.jsonArray.map { it.jsonPrimitive.content }.containsAll(listOf("node.execute", "store"))
        }
        return MoveReceipt(id, data.text("constellation"), active.keys, data.text("parity"))
    }

    override suspend fun counter(): MoveCounter {
        val response = dial.rpc("node.info", buildJsonObject { put("move_check", true) })
        return parseMoveCounter(response)
    }

    override suspend fun createAgent(): Scratch {
        check(created == null)
        val agent = dial.rpc("agent.create", buildJsonObject {
            put("name", name)
            put("description", "Disposable two-host move check")
            put("model", "profile/check")
            putJsonArray("tags") { add(kotlinx.serialization.json.JsonPrimitive(TAG)) }
        })
        val id = agent.text("id")
        require(id.isNotBlank() && tagged(agent) && agent.text("name") == name)
        created = id
        return Scratch(id, "", name)
    }

    override suspend fun createConversation(scratch: Scratch): String {
        check(created == scratch.agent)
        return dial.rpc("conversation.create", scratch.params()).text("id")
    }

    override suspend fun adopt(scratch: Scratch): Ownership {
        check(created == scratch.agent)
        val result = dial.rpc("node.agent.adopt", scratch.params())
        return Ownership(result.text("node_id"), result.number())
    }

    override suspend fun owner(scratch: Scratch): Ownership? {
        val result = dial.rpc("node.placement.get", scratch.params())
        val placement = result["placement"]?.takeUnless { it == JsonNull }?.jsonObject ?: return null
        if (placement.text("state") != "active" || placement.text("agent_id") != scratch.agent) return null
        val holder = placement["holder_node_id"]?.jsonPrimitive?.contentOrNull ?: return null
        return Ownership(holder, placement.number())
    }

    override suspend fun transfer(scratch: Scratch, target: String): Ownership {
        val result = dial.move(buildJsonObject {
            put("agent_id", scratch.agent)
            put("target_node_id", target)
        })
        return Ownership(result.getValue("epoch").jsonObject.text("claimant"), result.number())
    }

    override suspend fun turn(scratch: Scratch, text: String) {
        dial.send(scratch, text, expectRefusal = false)
    }

    suspend fun pairedTurn(scratch: Scratch, text: String) {
        check(created == scratch.agent && scratch.name == name && scratch.conversation.isNotBlank())
        dial.pairedTurn(scratch, text)
    }

    override suspend fun refusal(scratch: Scratch) = dial.send(scratch, "Check previous writer", expectRefusal = true)

    override suspend fun remember(scratch: Scratch, value: String) {
        check(created == scratch.agent)
        // Hand the scripted model a private instruction. Only its Write tool can edit the agent.
        val instruction = File(modelLog.absolutePath + ".memory")
        check(instruction.createNewFile())
        try {
            instruction.writeText(value)
            turn(scratch, "Save the move check marker in your memory")
        } finally {
            instruction.delete()
        }
    }

    override suspend fun snapshot(scratch: Scratch): Replica {
        val result = observeReplica(directory) { output ->
            ProcessBuilder(
                "bash", observer.absolutePath, "--snapshot", directory.absolutePath, scratch.agent, scratch.conversation,
            ).redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(output).start()
        }
        return Replica(
            result.getValue("hashes").jsonArray.map { it.jsonPrimitive.content },
            result.getValue("epochs").jsonArray.map { it.jsonPrimitive.long },
            result["checkpoint"]?.jsonPrimitive?.contentOrNull,
            result["installed"]?.jsonPrimitive?.contentOrNull,
            result.text("slow_answer").toBooleanStrict(),
            result["memory"]?.jsonPrimitive?.contentOrNull,
        )
    }

    override suspend fun prompts() = modelLog.readLines().filter(String::isNotBlank).map {
        Json.parseToJsonElement(it).jsonObject.getValue("messages").toString()
    }

    override suspend fun delete(scratch: Scratch) {
        val current = dial.rpc("agent.get", scratch.params())
        check(current.text("id") == scratch.agent && tagged(current) && current.text("name") == scratch.name)
        check(dial.rpc("agent.delete", scratch.params()).text("deleted") == "true")
    }

    private fun tagged(agent: JsonObject): Boolean =
        agent["tags"]?.jsonArray?.any { it.jsonPrimitive.content == TAG } == true

    private fun Scratch.params() = buildJsonObject { put("agent_id", agent) }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.number() = getValue("epoch").jsonObject.getValue("n").jsonPrimitive.long

    private companion object {
        const val TAG = "baken:move-check"
    }
}

/** Reject legacy responses, coerced JSON and any noncanonical value before recording evidence. */
internal fun parseMoveCounter(response: JsonObject): MoveCounter {
    val fields = response.getValue("move_check").jsonObject
    fun text(key: String) = fields.getValue(key).jsonPrimitive.also { check(it.isString) }.content

    val node = text("core_node_id")
    check(node.matches(Regex("[0-9a-f]{64}")))
    val generation = text("startup_id")
    val uuid = UUID.fromString(generation)
    check(uuid.version() == 4 && uuid.variant() == 2 && generation == uuid.toString())
    val sent = text("bytes_sent")
    val total = checkNotNull(sent.toULongOrNull())
    check(total.toString() == sent)
    return MoveCounter(node, generation, total)
}

/** Redirect stdout so neither a full pipe nor a stalled writer can hold the step open past its deadline. */
internal suspend fun observeReplica(directory: File, start: (File) -> Process): JsonObject = withContext(Dispatchers.IO) {
    val output = Files.createTempFile(directory.toPath(), ".move-snapshot-", ".json")
    try {
        val process = start(output.toFile())
        try {
            check(runInterruptible { process.waitFor(20, TimeUnit.SECONDS) }) { "Snapshot observer timed out" }
            check(process.exitValue() == 0)
            Json.parseToJsonElement(Files.readString(output)).jsonObject
        } finally {
            if (process.isAlive) withContext(NonCancellable) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Snapshot observer did not exit" }
            }
        }
    } finally {
        Files.deleteIfExists(output)
    }
}
