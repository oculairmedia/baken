package ca.oculair.baken.wrapper.search

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class SearchRow(val id: String, val date: String, val role: String, val text: String)

private val notices = Regex(
    """(?s)<(system-reminder|task-notification|external-tool-result|system|environment_context|turn_aborted)\b[^>]*>.*?(?:</\1>|$)""",
)
private val credentials = Regex(
    """(?i)-----BEGIN [^-]*PRIVATE KEY|\b(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-|AKIA|AIza|eyJ|glpat-)[\w.-]{8,}""" +
        """|://[^/\s:@]+:[^/\s@]+@|\bbearer\s+\S+|(?:password|passwd|pwd|secret|token|api[_ -]?key|private[_ -]?key|""" +
        """authorization|access[_ -]?key)["']?\s*(?:[:=]|is\b)""",
)

internal fun JsonObject.field(name: String): String? = (get(name) as? JsonPrimitive)?.content

internal fun searchRow(line: String): SearchRow? {
    val row = Json.parseToJsonElement(line) as? JsonObject ?: return null
    if ("message" in row && row.field("type") != "message") return null
    val msg = row["message"] as? JsonObject ?: row
    val role = msg.field("role")?.takeIf { it == "assistant" || it == "user" } ?: return null
    val body = msg.textBody() ?: return null
    if (body.contains("This message is from agent ") || credentials.containsMatchIn(body)) return null
    val text = sanitize(notices.replace(body, "")).trim().ifBlank { return null }
    val date = row.field("timestamp") ?: (msg["metadata"] as? JsonObject)?.field("created_at").orEmpty()
    return SearchRow(msg.field("id") ?: return null, date, role, text)
}

private fun JsonObject.textBody(): String? {
    val parts = get("content") as? JsonArray ?: return field("content")
    return parts.filterIsInstance<JsonObject>().filter { it.field("type") == "text" }
        .mapNotNull { it.field("text") }.joinToString("\n")
}

private val opaque = Regex("""[\w+/-]{32,}""")
private val identifier = Regex("""(?i)(?:[a-f0-9]{40}|[a-f0-9]{64}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})""")

private fun sanitize(text: String) = opaque.replace(text) { match ->
    val value = match.value
    when {
        identifier.matches(value) -> value
        value.startsWith('/') || value.count { it == '/' } >= 2 -> value
        value.none(Char::isDigit) || value.none(Char::isLetter) -> value
        else -> " "
    }
}
