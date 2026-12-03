package com.letta.mobile.nativebinding

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The committed consumer keep rules are exactly what the declaration renders. */
class NativeBindingKeepRulesTest {
    private val committed = File("../sharedLogic/${NativeBindingsPlugin.CONSUMER_RULES_FILE}")

    @Test
    fun `the committed consumer rules match NativeBindingSurface`() {
        assertTrue(committed.isFile, "missing $committed")
        assertEquals(
            R8KeepRules.render(),
            committed.readText().replace("\r\n", "\n"),
            "sharedLogic/${NativeBindingsPlugin.CONSUMER_RULES_FILE} is stale: run ./gradlew :sharedLogic:generateNativeBindingKeepRules",
        )
    }

    @Test
    fun `every Android binding package is kept whole`() {
        val rules = R8KeepRules.render()
        for (binding in NativeBindingSurface.bindingsFor(NativeTarget.ANDROID)) {
            for (pkg in binding.packages) assertTrue("-keep class $pkg.** { *; }" in rules, "no keep rule for $pkg")
        }
        for (pkg in listOf("computer.iroh", "com.letta.mobile.core.ffi", "org.automerge", "com.sun.jna")) {
            assertTrue("-keep class $pkg.** { *; }" in rules, "no keep rule for $pkg")
        }
    }
}
