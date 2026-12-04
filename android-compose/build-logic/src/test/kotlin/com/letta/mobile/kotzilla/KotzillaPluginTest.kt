package com.letta.mobile.kotzilla

import kotlin.test.Test
import kotlin.test.assertEquals

class KotzillaPluginTest {
    @Test
    fun `strips the Kotzilla compiler plugin jar and its options and keeps the rest`() {
        val args = listOf(
            "-Xjvm-default=all",
            "-Xplugin=/cache/io.kotzilla/kotzilla-plugin-3.0.1.jar",
            "-P", "plugin:io.kotzilla.kotzilla-plugin:enabled=true",
            "-Xplugin=/cache/compose-compiler-plugin.jar",
            "-P", "plugin:androidx.compose.compiler.plugins.kotlin:featureFlag=x",
            "-opt-in=kotlin.RequiresOptIn",
        )
        assertEquals(
            listOf(
                "-Xjvm-default=all",
                "-Xplugin=/cache/compose-compiler-plugin.jar",
                "-P", "plugin:androidx.compose.compiler.plugins.kotlin:featureFlag=x",
                "-opt-in=kotlin.RequiresOptIn",
            ),
            KotzillaPlugin.withoutKotzillaCompilerPlugin(args),
        )
    }
}
