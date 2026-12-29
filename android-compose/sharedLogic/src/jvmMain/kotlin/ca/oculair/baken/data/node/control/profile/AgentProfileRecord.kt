package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

internal fun verifyIdleHolding(heldHere: () -> Boolean, busy: () -> Boolean) {
    check(heldHere()) { "Agent is not held here" }
    check(!busy()) { "Agent is busy" }
}

internal fun replaceModel(record: Path, expected: String, replacement: String, verify: () -> Unit): String {
    require(Files.isRegularFile(record, NOFOLLOW_LINKS)) { "Agent record is unavailable" }
    val text = Files.readString(record)
    val span = modelToken(text)
    require(stringValue(span.value) == expected) { "Agent model does not match the profile binding" }
    verify()
    AtomicJsonFile.write(record, text.replaceRange(span.range, replacement), requireAtomic = true)
    return span.value
}

internal fun modelToken(text: String): MatchResult {
    require(Json.parseToJsonElement(text) is kotlinx.serialization.json.JsonObject) { "Agent record is not an object" }
    val tokens = TOKEN.findAll(text).iterator()
    var depth = 0
    var model: MatchResult? = null
    while (tokens.hasNext()) {
        val token = tokens.next()
        when (token.value) {
            "{", "[" -> depth++
            "}", "]" -> depth--
            else -> if (depth == 1 && isModelKey(text, token)) {
                require(model == null) { "Duplicate model field" }
                model = tokens.next().also { require(it.value.startsWith('"')) { "Model must be a string" } }
            }
        }
    }
    return requireNotNull(model) { "Agent record has no model" }
}

private fun isModelKey(text: String, token: MatchResult): Boolean = token.value.startsWith('"') &&
    text.asSequence().drop(token.range.last + 1).firstOrNull { !it.isWhitespace() } == ':' &&
    stringValue(token.value) == "model"

internal fun stringValue(text: String): String = (Json.parseToJsonElement(text) as JsonPrimitive).content

private val TOKEN = Regex(""""[^"\\]*(?:\\.[^"\\]*)*+"|[{}\[\]]|[^\s,:{}\[\]"]+""")
