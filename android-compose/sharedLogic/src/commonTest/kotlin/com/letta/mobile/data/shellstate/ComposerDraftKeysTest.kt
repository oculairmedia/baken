package com.letta.mobile.data.shellstate

import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shellstate.wire.ShellStateWire
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The draft area's keys sit in an allowed namespace, and a draft value always fits its entry. */
class ComposerDraftKeysTest {
    @Test
    fun theDraftNamespaceIsOneTheHostAllows() {
        assertTrue(ComposerDraftKeys.NAMESPACE in ShellStateWire.KEY_NAMESPACES)
        val key = assertNotNull(ComposerDraftKeys.keyFor(ConversationId("conv-0f3a9c")))
        assertTrue(ShellStateWire.isAllowedKey(key), key)
        assertTrue(ComposerDraftKeys.isDraftKey(key))
        assertFalse(ComposerDraftKeys.isDraftKey("appearance.theme"))
    }

    @Test
    fun anIdThatCannotFormAKeyHasNone() {
        assertNull(ComposerDraftKeys.keyFor(ConversationId("Conv With Spaces")))
        assertNull(ComposerDraftKeys.keyFor(ConversationId("c".repeat(ShellStateWire.MAX_KEY_CHARS))))
    }

    @Test
    fun aShortDraftIsKeptWhole() {
        assertEquals("hello", ComposerDraftKeys.fitted("hello"))
    }

    @Test
    fun aLongDraftKeepsTheLongestPrefixThatFits() {
        val text = "a\"b\\c\n".repeat(2_000)
        val fitted = ComposerDraftKeys.fitted(text)
        assertTrue(text.startsWith(fitted))
        assertTrue(encodedBytes(fitted) <= ComposerDraftKeys.MAX_VALUE_BYTES)
        assertTrue(encodedBytes(text.take(fitted.length + 1)) > ComposerDraftKeys.MAX_VALUE_BYTES)
    }

    @Test
    fun aCutNeverSplitsASurrogatePair() {
        val fitted = ComposerDraftKeys.fitted("😀".repeat(4_000))
        assertFalse(fitted.last().isHighSurrogate())
        assertTrue(encodedBytes(fitted) <= ComposerDraftKeys.MAX_VALUE_BYTES)
    }

    private fun encodedBytes(text: String): Int = JsonPrimitive(text).toString().encodeToByteArray().size
}
