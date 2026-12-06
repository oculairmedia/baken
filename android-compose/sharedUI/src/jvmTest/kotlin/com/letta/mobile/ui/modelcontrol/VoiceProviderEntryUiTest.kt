@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.modelcontrol

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.repository.modelcontrol.ProviderManagementState
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.voice.session.VoiceSetupDraft
import com.letta.mobile.data.voice.session.VoiceSetupStore
import com.letta.mobile.ui.chat.voice.LocalVoiceProviderPage
import com.letta.mobile.ui.chat.voice.LocalVoiceSetup
import com.letta.mobile.ui.chat.voice.LocalVoiceSetupPane
import com.letta.mobile.ui.chat.voice.VoiceSetupAccess
import com.letta.mobile.ui.providers.icons.ProviderIconTags
import com.letta.mobile.ui.settings.VoiceProviderPage
import com.letta.mobile.ui.theme.LettaDimens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The speech server is one of the providers on the Accounts page, opening the Voice settings pane. */
class VoiceProviderEntryUiTest {
    private val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())
    private val access = VoiceSetupAccess(store) { null }
    private val card = "${ProviderSettingsTags.CARD_PREFIX}$VOICE_PROVIDER_ID"

    private val actions = ProviderSettingsActions(
        management = ProviderManagementActions(
            onRefresh = {}, onQueryChange = {}, onFilterChange = {}, onToggleExpanded = {}, onExposedChange = {},
            onProviderExposedChange = { _, _ -> }, onConnect = {}, onDisconnect = {},
            form = ProviderFormActions(onChange = {}, onSubmit = {}, onDismiss = {}),
            onConfirmDisconnect = {}, onDismissDisconnect = {},
        ),
        onOpenSignIn = {}, onCheckSignIn = {}, onDismissSignIn = {}, onEdit = {},
    )

    private fun ComposeUiTest.showAccounts(width: Int = PANE_WIDTH) = setContent {
        MaterialTheme(colorScheme = lightColorScheme()) {
            CompositionLocalProvider(
                LocalVoiceSetup provides access,
                LocalVoiceSetupPane provides { _ -> Text(PANE_TEXT) },
                LocalVoiceProviderPage provides { modifier -> VoiceProviderPage(access, modifier) },
            ) {
                Box(Modifier.size(width.dp, PANE_HEIGHT.dp)) { ProviderSettingsPane(ProviderManagementState(), actions) }
            }
        }
    }

    @Test
    fun voiceCardOpensProvidersPageAndBackReturnsToAccounts() = runComposeUiTest {
        showAccounts()
        onNodeWithText(ModelControlStrings.OTHER_PROVIDERS).assertIsDisplayed()
        onNodeWithTag(card).assertIsDisplayed().assert(hasText(ModelControlStrings.VOICE_DESCRIPTION))
        onNodeWithTag(ProviderIconTags.GLYPH_PREFIX + VOICE_PROVIDER_ID, useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag(card).performClick()
        onNodeWithText(PANE_TEXT).assertDoesNotExist()
        onNodeWithTag(ProviderSettingsTags.VOICE_BACK).assertIsDisplayed()
        onNodeWithTag("settings-row-voice-url").assertIsDisplayed()
        onNodeWithTag(card).assertDoesNotExist()
        onNodeWithTag(ProviderSettingsTags.VOICE_BACK).performClick()
        onNodeWithTag(card).assertIsDisplayed()
        onNodeWithTag(ProviderSettingsTags.VOICE_BACK).assertDoesNotExist()
    }

    @Test
    fun aSavedServerListsVoiceAsConnectedWithItsAddress() = runComposeUiTest {
        assertNull(store.save(VoiceSetupDraft(SERVER, consent = true)))
        showAccounts()
        onNodeWithTag(card).assertIsDisplayed().assert(hasText(SERVER)).assert(hasText(ModelControlStrings.CONNECTED_BADGE))
        onNodeWithText(ModelControlStrings.NOTHING_CONNECTED).assertDoesNotExist()
        onNodeWithText(ModelControlStrings.OTHER_PROVIDERS).assertDoesNotExist()
    }

    @Test
    fun theVoiceCardAndItsMarkFitAtEveryViewport() {
        VIEWPORTS.forEach { width ->
            // The surface itself is `width` wide (density 1), so each viewport really lays out at its width.
            runDesktopComposeUiTest(width = width, height = PANE_HEIGHT) {
                showAccounts(width)
                val cardBounds = onNodeWithTag(card).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue(cardBounds.left >= 0.dp && cardBounds.right <= width.dp, "card overflows at ${width}dp: $cardBounds")
                val mark = onNodeWithTag(ProviderIconTags.GLYPH_PREFIX + VOICE_PROVIDER_ID, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
                assertEquals(LettaDimens.Orb.md, (mark.right - mark.left), "mark width at ${width}dp")
                assertEquals(LettaDimens.Orb.md, (mark.bottom - mark.top), "mark height at ${width}dp")
                assertTrue(mark.left >= cardBounds.left && mark.right <= cardBounds.right, "mark outside its card at ${width}dp")
            }
        }
    }

    @Test
    fun voicePageIsNotOfferedWithoutVoiceSupport() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Box(Modifier.size(PANE_WIDTH.dp, PANE_HEIGHT.dp)) { ProviderSettingsPane(ProviderManagementState(), actions) }
            }
        }
        onNodeWithTag(card).assertDoesNotExist()
        onNodeWithTag(ProviderSettingsTags.NAV_PREFIX + "voice").assertDoesNotExist()
    }

    private companion object {
        /** Phone, just below and above the wide breakpoint, and wide desktop. */
        val VIEWPORTS = listOf(360, 700, 760, 1200)
        const val SERVER = "https://speech.example.invalid"
        const val PANE_TEXT = "voice settings pane"
        const val PANE_WIDTH = 1040
        const val PANE_HEIGHT = 1400
    }
}
