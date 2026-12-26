package ca.oculair.baken.data.shellstate

import ca.oculair.baken.data.shellstate.wire.ShellStateWire
import kotlinx.serialization.json.JsonPrimitive
import kotlin.jvm.JvmInline

/**
 * The conversation a composer draft belongs to, as the draft area knows it: the conversation's id as plain text,
 * which [ComposerDraftKeys.keyFor] turns into an entry key. The draft area owns this type so it stays independent of
 * the app's data model; callers convert their own conversation id at the edge.
 */
@JvmInline
value class ComposerDraftConversation(val value: String)

/**
 * The composer-draft area of the shell state document: one entry per conversation, holding the unsent text the
 * person last typed there, so a crash, a reload or another device brings it back. Every key sits under [NAMESPACE],
 * one of the namespaces the host allows (`ShellStateWire.KEY_NAMESPACES`); the value is the draft as a JSON string.
 *
 * Drafts share the document with every other area, so this area keeps itself small: at most [MAX_SAVED_DRAFTS]
 * entries (the least recently written go first) and at most [MAX_VALUE_BYTES] per entry ([fitted] keeps the longest
 * prefix that fits).
 */
internal object ComposerDraftKeys {
    /** The namespace every draft key starts with. */
    const val NAMESPACE: String = "composer_draft."

    /** Most drafts the document keeps at once, so drafts never crowd out other areas' entries. */
    const val MAX_SAVED_DRAFTS: Int = 24

    /** Largest encoded draft value, in UTF-8 bytes: half of what one entry may hold, leaving the document room. */
    const val MAX_VALUE_BYTES: Int = ShellStateWire.MAX_VALUE_BYTES / 2

    /**
     * The entry key of [conversation]'s draft, or null when the id cannot form a valid key (characters outside the
     * key pattern, or too long); such a conversation keeps its draft in memory only.
     */
    fun keyFor(conversation: ComposerDraftConversation): String? =
        (NAMESPACE + conversation.value).takeIf(::isWritableKey)

    /** Whether [key] is a draft entry. */
    fun isDraftKey(key: String): Boolean = key.length > NAMESPACE.length && key.startsWith(NAMESPACE)

    /** [text], or its longest prefix whose encoded value fits [MAX_VALUE_BYTES], never ending in half a surrogate pair. */
    fun fitted(text: String): String {
        if (encodedBytes(text) <= MAX_VALUE_BYTES) return text
        var low = 0
        var high = text.length
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (encodedBytes(text.take(mid)) <= MAX_VALUE_BYTES) low = mid else high = mid - 1
        }
        return text.take(low).withoutDanglingSurrogate()
    }

    private fun isWritableKey(key: String): Boolean =
        key.length <= ShellStateWire.MAX_KEY_CHARS && ShellStateWire.KEY_PATTERN.matches(key)

    private fun encodedBytes(text: String): Int = JsonPrimitive(text).toString().encodeToByteArray().size

    private fun String.withoutDanglingSurrogate(): String =
        if (isNotEmpty() && last().isHighSurrogate()) dropLast(1) else this
}
