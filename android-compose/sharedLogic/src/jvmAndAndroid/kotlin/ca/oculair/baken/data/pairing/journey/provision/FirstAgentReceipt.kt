package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CompactAgentProfile
import ca.oculair.baken.data.pairing.journey.SetUpModel
import kotlinx.collections.immutable.persistentListOf
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Only the setup request and its resulting id, never the provider form. */
@Serializable
internal data class FirstAgentReceipt(
    val key: String,
    val name: String,
    val model: String,
    val local: Boolean,
    val id: String? = null,
    val version: Int = 1,
) {
    private val tag: String get() = "baken:first-setup:$key"

    fun params(handle: String): AgentCreateParams {
        val params = AgentCreateParams(name = name, model = handle, tags = persistentListOf(tag))
        return if (local) CompactAgentProfile.applyTo(params) else params
    }

    fun find(rows: JsonArray): String? = rows.filterIsInstance<JsonObject>()
        .singleOrNull { (it["tags"] as? JsonArray)?.contains(JsonPrimitive(tag)) == true }
        ?.get("id")?.jsonPrimitive?.content

}

internal data class SetupRequest(val name: String, val model: SetUpModel, val local: Boolean)

/** A crash before the result is stored leaves an intent to reconcile against the bundled server. */
internal class FirstAgentJournal(private val file: File) {
    private val backup = file.resolveSibling("${file.name}.intent")

    suspend fun read(): FirstAgentReceipt? = withContext(Dispatchers.IO) {
        readReceipt(file) ?: readReceipt(backup)
    }

    private fun readReceipt(source: File) = source.readSetup { text ->
        Json.decodeFromString<FirstAgentReceipt>(text).also {
            require(it.version == 1 && UUID.fromString(it.key).toString() == it.key)
            require(it.name.isNotBlank() && it.model.isNotBlank() && it.id?.isBlank() != true)
        }
    }

    suspend fun resume(roster: suspend () -> JsonArray): AgentId? = lock.withLock {
        val pending = read() ?: return@withLock null
        pending.id?.let { return@withLock AgentId(it) }
        pending.find(roster())?.let { complete(pending, AgentId(it)) }
    }

    suspend fun create(
        request: SetupRequest,
        roster: suspend () -> JsonArray,
        send: suspend (FirstAgentReceipt) -> AgentId,
    ): AgentId = lock.withLock {
        val pending = read()
        pending?.id?.let { return@withLock AgentId(it) }
        val rows = roster()
        pending?.find(rows)?.let { return@withLock complete(pending, AgentId(it)) }
        val key = pending?.key ?: UUID.randomUUID().toString()
        val intent = FirstAgentReceipt(key, request.name, request.model.id, request.local)
        write(intent, backup)
        write(intent)
        complete(intent, send(intent))
    }

    private suspend fun complete(intent: FirstAgentReceipt, id: AgentId): AgentId {
        write(intent.copy(id = id.value))
        return id
    }

    private suspend fun write(value: FirstAgentReceipt, target: File = file) = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        val temp = target.resolveSibling("${target.name}.tmp")
        temp.outputStream().use {
            it.write(Json.encodeToString(FirstAgentReceipt.serializer(), value).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        backup.delete()
        file.delete()
    }

    private companion object {
        val lock = Mutex()
    }
}
