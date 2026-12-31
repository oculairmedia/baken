package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.pairing.journey.SetUpModel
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Only the setup request and its resulting id, never the provider form. */
@Serializable
internal data class FirstAgentReceipt(
    val key: String,
    val name: String,
    val model: String,
    val local: Boolean,
    val existing: Set<String>,
    val id: String? = null,
) {
    fun params(handle: String) = AgentCreateParams(name = name, model = handle, metadata = mapOf(MARKER to JsonPrimitive(key)))

    /** Some roster projections omit metadata. Never claim a namesake that predates this request. */
    fun find(rows: JsonArray): String? {
        val agents = rows.map { it.jsonObject }.filterNot { it.getValue("id").jsonPrimitive.content in existing }
        val marked = agents.firstOrNull { (it["metadata"] as? JsonObject)?.get(MARKER) == JsonPrimitive(key) }
        val match = marked ?: agents.filter { it["name"] == JsonPrimitive(name) }.singleOrNull()
        return match?.getValue("id")?.jsonPrimitive?.content
    }

    companion object {
        private const val MARKER = "baken_first_setup"
    }
}

/** A crash before the result is stored leaves an intent to reconcile against the bundled server. */
internal class FirstAgentJournal(private val file: File) {
    suspend fun read(): FirstAgentReceipt? = withContext(Dispatchers.IO) {
        if (file.isFile) Json.decodeFromString<FirstAgentReceipt>(file.readText()) else null
    }

    suspend fun create(
        name: String,
        model: SetUpModel,
        local: Boolean,
        roster: suspend () -> JsonArray,
        send: suspend (FirstAgentReceipt) -> AgentId,
    ): AgentId = lock.withLock {
        val pending = read()
        pending?.id?.let { return@withLock AgentId(it) }
        val rows = roster()
        pending?.find(rows)?.let { return@withLock complete(pending, AgentId(it)) }
        val ids = rows.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
        val intent = FirstAgentReceipt(UUID.randomUUID().toString(), name, model.id, local, ids)
        write(intent)
        complete(intent, send(intent))
    }

    private suspend fun complete(intent: FirstAgentReceipt, id: AgentId): AgentId {
        write(intent.copy(id = id.value))
        return id
    }

    private suspend fun write(value: FirstAgentReceipt) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val temp = file.resolveSibling("${file.name}.tmp")
        temp.outputStream().use {
            it.write(Json.encodeToString(FirstAgentReceipt.serializer(), value).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun clear() = withContext(Dispatchers.IO) { file.delete() }

    private companion object {
        val lock = Mutex()
    }
}
