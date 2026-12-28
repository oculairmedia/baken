package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class MissingAgentProfiles(val counts: Map<String, Int>) :
    IllegalArgumentException("Missing profiles: " + counts.toSortedMap().entries.joinToString { "${it.key} (${it.value})" })

internal fun planAgentProfileEdits(
    backend: Path,
    agent: AgentId,
    encoded: String,
    bindings: Map<String, String>,
    choices: Map<String, String>,
): List<ProfileEdit> {
    val folder = backend.resolve("agents")
    require(Files.isDirectory(backend, NOFOLLOW_LINKS) && Files.isDirectory(folder, NOFOLLOW_LINKS))
    val own = folder.resolve("$encoded.json")
    val record = requireNotNull(readProfileObject(own)) { "Agent record is unreadable" }
    val candidates = mutableListOf<ModelCandidate>()
    candidate("agents/$encoded.json", own, record)?.let(candidates::add)
    candidates += conversationModels(backend, agent)
    val counts = candidates.groupingBy { it.handle }.eachCount()
    val byHandle = bindings.entries.filter { (profile, _) ->
        profile.startsWith("profile/") && isValidProfileId(profile.removePrefix("profile/"))
    }.groupBy({ it.value }, { it.key })
    val missing = counts.keys.filterNot(byHandle::containsKey)
    if (missing.isNotEmpty()) throw MissingAgentProfiles(counts.filterKeys { it in missing })
    val selected = counts.keys.associateWith { handle -> chooseProfile(handle, byHandle.getValue(handle), choices) }
    return candidates.map { ProfileEdit(it.path, it.token, JsonPrimitive(selected.getValue(it.handle)).toString()) }
}

private fun chooseProfile(handle: String, matches: List<String>, choices: Map<String, String>): String {
    val selected = choices[handle] ?: matches.singleOrNull()
    return requireNotNull(selected?.takeIf { it in matches }) { "Choose a matching profile for $handle" }
}

private fun conversationModels(backend: Path, agent: AgentId): List<ModelCandidate> {
    val directory = backend.resolve("conversations")
    if (Files.notExists(directory, NOFOLLOW_LINKS)) return emptyList()
    require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Conversation directory is unreadable" }
    val candidates = mutableListOf<ModelCandidate>()
    var unreadable = 0
    Files.newDirectoryStream(directory).use { entries ->
        entries.forEach { folder ->
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return@forEach
            val file = folder.resolve("conversation.json")
            val record = readProfileObject(file)
            if (record == null) {
                if (defaultOwner(folder) == agent.value) unreadable++
            } else if (conversationOwner(record) == agent.value) {
                val item = runCatching { candidate("conversations/${folder.fileName}/conversation.json", file, record) }
                if (item.isFailure) unreadable++ else item.getOrNull()?.let(candidates::add)
            }
        }
    }
    require(unreadable == 0) { "$unreadable unreadable conversations for this agent" }
    return candidates.sortedBy { it.path }
}

private data class ModelCandidate(val path: String, val handle: String, val token: String)

private fun candidate(path: String, file: Path, record: JsonObject): ModelCandidate? {
    require(PROFILE_RECORD_PATH.matches(path)) { "Invalid profile record path" }
    val handle = directOrProfileModel(record)?.takeUnless { it.startsWith("profile/") } ?: return null
    val token = modelToken(Files.readString(file)).value
    check(stringValue(token) == handle) { "Record changed while planning profile migration" }
    return ModelCandidate(path, handle, token)
}

internal fun readProfileObject(path: Path): JsonObject? = runCatching {
    if (Files.isRegularFile(path, NOFOLLOW_LINKS)) Json.parseToJsonElement(Files.readString(path)) as? JsonObject else null
}.getOrNull()

// I2 inspects only a nonempty top-level string, not nested model_settings.
internal fun directOrProfileModel(record: JsonObject): String? = record.text("model")?.takeIf { it.isNotEmpty() }

internal fun conversationOwner(record: JsonObject): String? = record.text("agent_id") ?: record.text("agentId")

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun defaultOwner(folder: Path): String? = runCatching {
    Base64.getUrlDecoder().decode(folder.fileName.toString()).decodeToString(throwOnInvalidSequence = true)
        .takeIf { it.startsWith("default:") }?.removePrefix("default:")
}.getOrNull()

private val PROFILE_RECORD_PATH = Regex("(?:agents/[A-Za-z0-9_-]+|conversations/[A-Za-z0-9_-]+/conversation)\\.json")
