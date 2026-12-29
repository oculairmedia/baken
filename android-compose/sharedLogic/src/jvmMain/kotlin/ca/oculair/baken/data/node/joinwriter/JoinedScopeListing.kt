package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class JoinedScopeListing(
    val scopes: Set<AppServerRuntimeScope>,
    val blocked: Set<String>,
    val unreadable: Int,
)

internal class JoinedScopeReader(private val backend: Path, read: (Path) -> String = { Files.readString(it) }) {
    private val cache = JoinedRecordCache(read)

    fun scan(): JoinedScopeListing {
        cache.begin()
        val scopes = mutableSetOf<AppServerRuntimeScope>()
        val blocked = mutableSetOf<String>()
        var unreadable = 0
        backend.resolve("agents").visitRecords { file ->
            if (!file.fileName.toString().endsWith(".json")) return@visitRecords
            val agent = cache.read(file)?.text("id")
            if (agent == null) unreadable++ else scopes += AppServerRuntimeScope(agent, "default")
        }
        backend.resolve("conversations").visitRecords { folder ->
            if (!Files.isDirectory(folder)) return@visitRecords
            val record = cache.read(folder.resolve("conversation.json"))
            val key = decodeKey(folder.fileName.toString())
            val agent = record?.text("agent_id") ?: record?.text("agentId")
            val id = record?.text("id") ?: key?.fallbackId()
            if (agent != null && id != null) {
                scopes += AppServerRuntimeScope(agent, id)
            } else {
                unreadable++
                key?.owner()?.let { blocked += it }
            }
        }
        cache.prune()
        return JoinedScopeListing(scopes, blocked, unreadable)
    }

}

private fun Path.visitRecords(visit: (Path) -> Unit) {
    if (!Files.notExists(this)) Files.newDirectoryStream(this).use { it.forEach(visit) }
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)
    ?.takeIf { it.isString && it.content.isNotBlank() }?.content

private fun decodeKey(name: String): String? = runCatching {
    Base64.getUrlDecoder().decode(name).decodeToString(throwOnInvalidSequence = true)
}.getOrNull()

private fun String.owner(): String? = takeIf { startsWith("default:") }
    ?.substringAfter(':')?.takeIf { it.isNotBlank() }

private fun String.fallbackId(): String? = when {
    owner() != null -> "default"
    startsWith("conversation:") -> substringAfter(':').takeIf { it.isNotBlank() }
    else -> null
}
