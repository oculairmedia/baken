package com.letta.mobile.ui.navigation

import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveScaffoldSemanticsSourceTest {
    @Test
    fun rootExposesTestTagsAsResourceIds() {
        val source = java.io.File("src/main/java/com/letta/mobile/ui/navigation/AdaptiveScaffold.kt").readText()

        assertTrue(source.contains("testTagsAsResourceId = true"))
    }
}
