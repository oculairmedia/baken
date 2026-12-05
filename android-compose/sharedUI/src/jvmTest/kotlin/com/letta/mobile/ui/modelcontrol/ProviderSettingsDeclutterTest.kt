@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.modelcontrol

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.audit.UiAuditFixtures
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LocalHostTitlesPage
import com.letta.mobile.ui.host.ProvideLettaHost
import com.letta.mobile.ui.theme.LettaDimens
import kotlin.test.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Providers names itself once and reaches API keys from its section nav only, at every audited width:
 * no inline "Have an API key instead?" link under the sign-in note, and no second "Providers" heading
 * over the nav column when the window header already names the page.
 */
class ProviderSettingsDeclutterTest {
    private val widths = listOf(360, 700, 760, 1200)

    /** The pane at [width] dp; tall enough that every Accounts item is composed. [hostHeader] stands in for the window header. */
    private fun ComposeUiTest.show(width: Int, hostHeader: Boolean) {
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                ProvideLettaHost(LettaHost.Pointer) {
                    CompositionLocalProvider(LocalHostTitlesPage provides hostHeader) {
                        Column(Modifier.size(width.dp, FRAME_HEIGHT.dp)) {
                            if (hostHeader) Text(ModelControlStrings.PROVIDERS)
                            ProviderSettingsPane(ModelControlUiFixtures.managementState(), UiAuditFixtures.providerActions)
                        }
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.providersTitles(): Int = onAllNodesWithText(ModelControlStrings.PROVIDERS).fetchSemanticsNodes().size

    @Test
    fun noApiKeyLinkAtAnyWidthAndTheNavEntryOpensApiKeys() = widths.forEach { width ->
        runComposeUiTest {
            show(width, hostHeader = true)
            onNodeWithText(ModelControlStrings.SIGN_IN_NOTE).assertExists()
            onNodeWithText(REMOVED_LINK).assertDoesNotExist()
            onNodeWithTag(API_KEYS_NAV).assertIsDisplayed().performClick()
            onNode(hasText(ProviderSettingsPage.API_KEYS.label) and isHeading()).assertExists()
            onNodeWithText(ModelControlStrings.API_KEYS_SUBTITLE).assertIsDisplayed()
        }
    }

    @Test
    fun withAHostHeaderProvidersIsNamedOnceAndTheNavStartsWithAccounts() = widths.forEach { width ->
        runComposeUiTest {
            show(width, hostHeader = true)
            assertEquals(1, providersTitles(), "only the window header names Providers at $width dp")
            onNode(hasText(ModelControlStrings.PROVIDERS) and isHeading()).assertDoesNotExist()
            if (width.dp >= LettaDimens.Pane.wideBreakpoint) {
                val pane = onNodeWithTag(ProviderSettingsTags.PANE).getBoundsInRoot()
                val accounts = onNodeWithTag(ACCOUNTS_NAV).getBoundsInRoot()
                val offset = accounts.top - pane.top - LettaDimens.Space.md
                assertTrue(abs(offset.value) < GEOMETRY_TOLERANCE, "Accounts opens the nav column at $width dp, off by $offset")
            }
        }
    }

    @Test
    fun withoutAHostHeaderTheNavColumnStillNamesProviders() = runComposeUiTest {
        show(1200, hostHeader = false)
        onNode(hasText(ModelControlStrings.PROVIDERS) and isHeading()).assertIsDisplayed()
        assertEquals(1, providersTitles())
    }

    private companion object {
        const val FRAME_HEIGHT = 2000
        const val GEOMETRY_TOLERANCE = 0.5f
        const val REMOVED_LINK = "Have an API key instead?"
        val API_KEYS_NAV = "${ProviderSettingsTags.NAV_PREFIX}${ProviderSettingsPage.API_KEYS.name.lowercase()}"
        val ACCOUNTS_NAV = "${ProviderSettingsTags.NAV_PREFIX}${ProviderSettingsPage.ACCOUNTS.name.lowercase()}"
    }
}
