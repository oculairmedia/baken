@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.pages.plugins

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.plugin.catalog.PluginsPageController
import com.letta.mobile.data.plugin.catalog.inMemoryLiveViewsSetting
import com.letta.mobile.ui.devfixtures.FakePluginCatalog
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LettaPaneDefaults
import com.letta.mobile.ui.host.LocalLettaHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * "Disable all plugins" is a bulk action over installed plugins: it draws only while at least one is
 * installed, at every audited width, and leaves with the last one.
 */
class PluginsPageDisableAllTest {
    private val widths = listOf(360, 700, 760, 1200)

    private fun ComposeUiTest.show(catalog: FakePluginCatalog, width: Int) {
        val controller = PluginsPageController(
            catalog,
            CoroutineScope(Dispatchers.Unconfined),
            inMemoryLiveViewsSetting(false),
            hashing = EmptyCoroutineContext,
        )
        // Pointer containers (dialogs) everywhere, the phone's sheet included: the test draws no window insets.
        val host = LettaHost.Pointer.copy(sheet = LettaPaneDefaults.Dialog)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLettaHost provides host) {
                    Box(Modifier.size(width.dp, FRAME_HEIGHT.dp)) {
                        val state by controller.state.collectAsState()
                        PluginsPage(state, controller)
                    }
                }
            }
        }
    }

    @Test
    fun withNoPluginInstalledThereIsNoDisableAll() = widths.forEach { width ->
        runComposeUiTest {
            show(FakePluginCatalog(), width)
            onNodeWithText(EMPTY).assertIsDisplayed()
            onNodeWithTag(PluginsPageTags.LIVE_VIEWS).assertIsDisplayed()
            onNodeWithTag(PluginsPageTags.DISABLE_ALL).assertDoesNotExist()
            onNodeWithText(DISABLE_ALL).assertDoesNotExist()
        }
    }

    @Test
    fun withOnePluginInstalledDisableAllDrawsInsideThePage() = widths.forEach { width ->
        runComposeUiTest {
            show(FakePluginCatalog(installed = FakePluginCatalog.SamplePlugins.take(1)), width)
            val button = onNodeWithTag(PluginsPageTags.DISABLE_ALL).assertIsDisplayed().getBoundsInRoot()
            assertTrue(button.bottom <= FRAME_HEIGHT.dp, "Disable all sits inside the page at $width dp")
            onNodeWithText(EMPTY).assertDoesNotExist()
        }
    }

    @Test
    fun removingTheLastPluginTakesDisableAllWithIt() = runComposeUiTest {
        val only = FakePluginCatalog.SamplePlugins.first()
        show(FakePluginCatalog(installed = listOf(only)), 760)
        onNodeWithTag(PluginsPageTags.DISABLE_ALL).assertExists()
        onNodeWithTag(PluginsPageTags.remove(only.id)).performClick()
        onNodeWithTag(PluginsPageTags.REMOVE_CONFIRM).performClick()
        onNodeWithText(EMPTY).assertIsDisplayed()
        onNodeWithTag(PluginsPageTags.DISABLE_ALL).assertDoesNotExist()
    }

    private companion object {
        const val FRAME_HEIGHT = 900
        const val EMPTY = "No plugins installed"
        const val DISABLE_ALL = "Disable all plugins"
    }
}
