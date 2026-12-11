package com.letta.mobile.data.controller.node.iroh.voice.v2.turn

import com.letta.mobile.data.controller.node.iroh.LocalBackendAdminStore
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.backend.port.PersonaTrim
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** An agent's memory blocks as stored: label to raw text (front matter included). Empty when it has none or none can be read. */
internal fun interface AgentMemoryBlocks {
    fun blocksOf(agent: AgentId): Map<String, String>
}

/** The blocks of the letta-code local backend under [localBackendDir]: one per `memfs/<agent>/memory/system/<label>.md`. */
internal fun localBackendMemory(localBackendDir: File): AgentMemoryBlocks {
    val store = LocalBackendAdminStore(localBackendDir)
    return AgentMemoryBlocks { agent ->
        runCatching { store.blocksForAgentProjected(agent.value) }.getOrNull().orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { block -> block.text("label")?.let { label -> label to block.text("value").orEmpty() } }
            .toMap()
    }
}

private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/**
 * Which of an agent's memory blocks says who it is, and that block's text made fit to be spoken from. The voice and the agent are
 * one entity, so the voice is told the agent's own first-person persona rather than a line about it.
 *
 * The block, deterministically (labels compared case-insensitively, ties broken by sorted label):
 *  1. the block labelled `persona`, Letta's convention;
 *  2. else a block whose front-matter `description` starts with "Who I am", or whose label is the agent's name or the first
 *     word of it (an agent that names its persona after itself, as `meridian.md` does);
 *  3. else none: the caller keeps the one-line description.
 * The `human` block is never chosen: it holds facts about the user, which are context, not identity. No other block is merged in.
 * Neither is the `identity` block: that is the agent's short self-description ([identityBlockOf]), told to the voice on its own.
 */
internal object PersonaMemory {
    /**
     * The most characters of the agent's `identity` block the voice is told. The block is meant to be short (about 600
     * characters, first person, identity only) because it opens and closes the voice's instructions; a longer one is cut at a
     * sentence so the reserved identity can never crowd the persona and the chat out of the budget.
     */
    const val IDENTITY_MAX_CHARS = 800

    private const val PERSONA_LABEL = "persona"
    private const val HUMAN_LABEL = "human"
    private const val IDENTITY_LABEL = "identity"
    private const val WHO_I_AM = "who i am"

    /**
     * The agent's short shared self-description: the block labelled `identity` (case-insensitively, ties broken by sorted
     * label), cleaned as the persona is ([forVoice]: front matter stripped, credential-looking lines dropped, no markup) and cut
     * at a sentence to [IDENTITY_MAX_CHARS]. The chat agent carries the same block in its system memory, so chat and voice
     * share one self-description. Null when the agent has none, or nothing is left of it.
     */
    fun identityBlockOf(blocks: Map<String, String>): String? {
        val raw = blocks.entries.sortedBy { it.key }.firstOrNull { it.key.equals(IDENTITY_LABEL, ignoreCase = true) }?.value
        val clean = raw?.let(::forVoice) ?: return null
        return PersonaTrim.fit(clean, IDENTITY_MAX_CHARS)
    }

    /** The persona text of [blocks] for the agent called [agentName], cleaned for voice; null when no block is the persona. */
    fun identityOf(blocks: Map<String, String>, agentName: String?): String? {
        val candidates = blocks.entries.filter { it.key.lowercase() !in notThePersona }.sortedBy { it.key }
        val chosen = candidates.firstOrNull { it.key.equals(PERSONA_LABEL, ignoreCase = true) }
            ?: candidates.firstOrNull { (label, text) -> namesItself(label, text, agentName) }
        return chosen?.value?.let(::forVoice)
    }

    private fun namesItself(label: String, text: String, agentName: String?): Boolean {
        val description = frontMatterDescription(text)
        if (description != null && description.lowercase().startsWith(WHO_I_AM)) return true
        val name = agentName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val firstWord = name.split(whitespace).first()
        return label.equals(name, ignoreCase = true) || label.equals(firstWord, ignoreCase = true)
    }

    /**
     * [raw] as the voice reads it: the YAML front matter stripped, any line that looks like a credential dropped, markup
     * characters removed (the voice server wraps its prompt in `<system>` tags), headings turned into lead-ins, code ticks and
     * link brackets dropped, and paragraphs kept as paragraphs. Null when nothing is left.
     */
    fun forVoice(raw: String): String? {
        val lines = withoutFrontMatter(raw.replace("\r\n", "\n")).lines()
            .filterNot(::looksLikeCredential)
            .map(::plainLine)
        return lines.joinToString("\n").replace(blankRun, "\n\n").trim().takeIf { it.isNotEmpty() }
    }

    /** One line as spoken from: a heading `# How I sound` becomes `How I sound:`, the lead-in of what follows it. */
    private fun plainLine(line: String): String {
        val isHeading = heading.containsMatchIn(line)
        val unmarked = markup.replace(line, " ").replace(heading, "").replace("`", "").replace("[[", "").replace("]]", "")
        val plain = inlineSpace.replace(unmarked, " ").trim()
        return if (isHeading && plain.isNotEmpty() && !plain.endsWith(":")) "$plain:" else plain
    }

    private fun withoutFrontMatter(text: String): String {
        val match = frontMatter.find(text) ?: return text
        return text.substring(match.range.last + 1)
    }

    private fun frontMatterDescription(text: String): String? {
        val block = frontMatter.find(text.replace("\r\n", "\n"))?.groupValues?.get(1) ?: return null
        return block.lines().firstNotNullOfOrNull { descriptionLine.matchEntire(it.trim())?.groupValues?.get(1) }
            ?.trim()?.trim('"', '\'')
    }

    /** A line that names or carries a secret: a key pattern, a bearer token, a PEM block, a `password:` style assignment. */
    internal fun looksLikeCredential(line: String): Boolean = credentialPatterns.any { it.containsMatchIn(line) }

    private val notThePersona = setOf(HUMAN_LABEL, IDENTITY_LABEL)
    private val whitespace = Regex("\\s+")
    private val inlineSpace = Regex("[ \\t]+")
    private val blankRun = Regex("\\n{3,}")
    private val markup = Regex("[<>]|[\\p{Cntrl}&&[^\\n\\t]]")
    private val heading = Regex("^\\s*#{1,6}\\s+")
    private val frontMatter = Regex("\\A---[ \\t]*\\n(.*?)\\n---[ \\t]*(\\n|\\z)", RegexOption.DOT_MATCHES_ALL)
    private val descriptionLine = Regex("description\\s*:\\s*(.*)", RegexOption.IGNORE_CASE)
    private val credentialPatterns = listOf(
        Regex("\\b(sk|pk|rk)-[A-Za-z0-9_-]{16,}"),
        Regex("\\b(ghp|gho|ghu|ghs|ghr|github_pat)_[A-Za-z0-9_]{16,}"),
        Regex("\\bxox[abposr]-[A-Za-z0-9-]{10,}"),
        Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        Regex("\\bAIza[0-9A-Za-z_-]{30,}"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Regex("\\bBearer\\s+[A-Za-z0-9._~+/=-]{16,}", RegexOption.IGNORE_CASE),
        Regex(
            "\\b(password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|token|private[_-]?key)\\s*[:=]\\s*\\S{6,}",
            RegexOption.IGNORE_CASE,
        ),
        // A long unbroken run of key-like characters with digits in it: no word a persona speaks looks like that.
        Regex("(?=[A-Za-z0-9+/_=-]*[0-9])[A-Za-z0-9+/_=-]{40,}"),
    )
}
