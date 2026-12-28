package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.smallJsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** Offline counterpart to AgentProfileAssigner's live RPC. The caller holds the idle writer fence. */
internal fun assignAgentProfileRecord(
    backend: Path,
    agent: AgentId,
    profileId: String,
    profileEnvironment: Map<String, String>,
    heldHere: () -> Boolean,
    busy: () -> Boolean,
): AgentProfileUndo {
    require(isValidProfileId(profileId))
    val handle = ModelProfileOption(profileId, profileId, null).qualifiedHandle
    val bindings = RuntimeModelProfiles.handles(profileEnvironment) { smallJsonObject(File(it)) }
    val bound = requireNotNull(bindings[handle]) { "Profile $profileId is not bound here" }
    require('/' in bound && !bound.startsWith("profile/"))
    val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(agent.value.encodeToByteArray())
    val record = backend.resolve("agents/$encoded.json")
    val assigned = JsonPrimitive(handle).toString()
    verifyIdleHolding(heldHere, busy)
    val old = replaceModel(record, bound, assigned) { verifyIdleHolding(heldHere, busy) }
    return AgentProfileUndo(bound) {
        verifyIdleHolding(heldHere, busy)
        replaceModel(record, handle, old) { verifyIdleHolding(heldHere, busy) }
    }
}

internal class AgentProfileUndo(val oldValue: String, val restore: () -> Unit)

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

private val TOKEN = Regex(""""(?:[^"\\]|\\.)*"|[{}\[\]]|[^\s,:{}\[\]"]+""")
