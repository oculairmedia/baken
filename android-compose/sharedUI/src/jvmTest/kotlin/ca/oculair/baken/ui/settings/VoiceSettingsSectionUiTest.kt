@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.session.VoiceSetupDraft
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Voice settings section: validation, consent, the key field only where keys are kept, Save and Test. */
class VoiceSettingsSectionUiTest {
    private val settings = InMemorySecureSettingsStore()
    private val secrets = InMemorySecureSettingsStore()
    private val checked = mutableListOf<VoiceSetupDraft>()

    private fun access(keepsKeys: Boolean = true, answer: VoiceErrorCode? = null) =
        VoiceSetupAccess(VoiceSetupStore(settings, secrets.takeIf { keepsKeys })) { draft ->
            checked += draft
            answer
        }

    /** The section scrolls in its page, as in the app: how many rows come before a button depends on the platform. */
    @Composable
    private fun Page(content: @Composable () -> Unit) {
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }
    }

    private fun row(key: String) = SettingsSectionTags.ROW_PREFIX + key

    private fun action(key: String) = SettingsSectionTags.ACTION_PREFIX + key

    @Test
    fun savingAPlainUrlWithConsentMakesVoiceModeReady() = runComposeUiTest {
        val access = access()
        var ready: Boolean? = null
        setContent { Page { VoiceSettingsSection(access, onSaved = { ready = it }) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).performScrollTo().performTextInput("http://127.0.0.1:8880")
        onNodeWithTag(row(VoiceSettingsKeys.CONSENT)).performScrollTo().performClick()
        onNodeWithTag(action(VoiceSettingsKeys.SAVE)).performScrollTo().performClick()
        onNodeWithText("Saved.").assertExists()
        assertEquals(true, ready)
        assertEquals(SpeechEndpointUrl("http://127.0.0.1:8880"), access.store.setup.value.endpoint.baseUrl)
        assertNull(access.store.setup.value.gap)
    }

    @Test
    fun providerPageSavesLocalServerAndConsent() = runComposeUiTest {
        val access = access()
        setContent { MaterialTheme { VoiceProviderPage(access) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).performScrollTo().performTextInput("http://127.0.0.1:8880")
        onNodeWithTag(row(VoiceSettingsKeys.CONSENT)).performScrollTo().performClick()
        onNodeWithTag(action(VoiceSettingsKeys.SAVE)).performScrollTo().performClick()
        assertEquals(SpeechEndpointUrl("http://127.0.0.1:8880"), access.store.setup.value.endpoint.baseUrl)
        assertNull(access.store.setup.value.gap)
    }

    @Test
    fun anAddressWithAQueryShowsItsProblemAndCannotBeSaved() = runComposeUiTest {
        setContent { Page { VoiceSettingsSection(access()) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).performScrollTo().performTextInput("https://speech.example.net/?x=1")
        onNodeWithText("Use a plain http or https address, without a query or a login.").assertExists()
        onNodeWithTag(action(VoiceSettingsKeys.SAVE)).assertIsNotEnabled()
        onNodeWithTag(action(VoiceSettingsKeys.TEST)).assertIsNotEnabled()
    }

    @Test
    fun theTestOnlyChecksReachabilityAndSaysWhatHappened() = runComposeUiTest {
        val access = access(answer = VoiceErrorCode.UNREACHABLE)
        setContent { Page { VoiceSettingsSection(access) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).performScrollTo().performTextInput("https://speech.example.net")
        onNodeWithTag(action(VoiceSettingsKeys.TEST)).performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { checked.isNotEmpty() }
        onNodeWithText("Couldn't reach the speech server.").assertExists()
        assertTrue(access.store.setup.value.endpoint.baseUrl == null, "a test stores nothing")
    }

    @Test
    fun theKeyFieldIsLeftOutWhereNoSecureStoreKeepsKeys() = runComposeUiTest {
        setContent { Page { VoiceSettingsSection(access(keepsKeys = false)) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).assertExists()
        onNodeWithTag(row(VoiceSettingsKeys.KEY)).assertDoesNotExist()
    }

    @Test
    fun aTypedKeyGoesOnlyToTheSecureStore() = runComposeUiTest {
        setContent { Page { VoiceSettingsSection(access()) } }
        onNodeWithTag(row(VoiceSettingsKeys.URL)).performScrollTo().performTextInput("https://speech.example.net")
        onNodeWithTag(row(VoiceSettingsKeys.KEY)).performScrollTo().performTextInput("sk-voice")
        onNodeWithTag(row(VoiceSettingsKeys.CONSENT)).performScrollTo().performClick()
        onNodeWithTag(action(VoiceSettingsKeys.SAVE)).performScrollTo().performClick()
        waitForIdle()
        assertEquals("sk-voice", secrets.getString(VoiceSetupStore.KEY_API_KEY))
        assertNull(settings.getString(VoiceSetupStore.KEY_API_KEY))
    }
}
