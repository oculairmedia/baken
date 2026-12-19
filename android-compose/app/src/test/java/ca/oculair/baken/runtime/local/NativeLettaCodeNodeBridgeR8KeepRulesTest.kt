package ca.oculair.baken.runtime.local

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLettaCodeNodeBridgeR8KeepRulesTest {
    @Test
    fun proguardRulesKeepJniBridgeCallbacksAndNativeMethods() {
        val rules = File("proguard-rules.pro").readText()

        assertTrue(
            rules.contains("-keep class ca.oculair.baken.runtime.local.NativeLettaCodeNodeBridge { *; }")
        )
        assertTrue(
            rules.contains("-keepclassmembers class ca.oculair.baken.runtime.local.NativeLettaCodeNodeBridge") &&
                rules.contains("public static *** onNativeStdoutLine(java.lang.String);") &&
                rules.contains("public static *** onNativeStderrLine(java.lang.String);")
        )
        assertTrue(
            rules.contains("-keepclasseswithmembernames class ca.oculair.baken.runtime.local.**") &&
                rules.contains("native <methods>;")
        )
    }
}
