package com.letta.mobile.embedded

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The letta.js patch pipeline runs the host's lcp steps on letta.js as published, before anything else. */
class LettaJsPatchesTest {
    private val patchesDirectory = File("../letta-code-runtime/patches")

    @Test
    fun `the lcp steps run first and the unicode transform right after them`() {
        val scripts = LETTA_JS_PATCHES.filterIsInstance<LettaJsPatch.Script>().map(LettaJsPatch.Script::file)
        assertEquals(listOf("apply-lcp-patches.mjs", "transform-unicode-property.mjs"), scripts.take(2))
        assertEquals(LETTA_JS_PATCHES.first(), LETTA_JS_PATCHES.filterIsInstance<LettaJsPatch.Script>().first())
    }

    @Test
    fun `every patch script the pipeline runs is in the repository`() {
        LETTA_JS_PATCHES.filterIsInstance<LettaJsPatch.Script>().forEach { patch ->
            assertTrue(File(patchesDirectory, patch.file).isFile, "missing ${patch.file} under ${patchesDirectory.absolutePath}")
        }
        assertTrue(File("../../scripts/appserver/runtime-patches/letta-code-patch-loader.mjs").isFile)
        assertTrue(File("../../scripts/appserver/runtime-patches/$PROFILE_PROVIDER_ASSET").isFile)
    }
}
