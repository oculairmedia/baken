@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.routing.RoutingAgentId
import com.letta.mobile.data.voice.routing.VoiceRoutingAgent
import com.letta.mobile.data.voice.routing.VoiceRoutingSettings
import com.letta.mobile.data.voice.routing.VoiceRoutingState
import com.letta.mobile.data.voice.routing.WakeCatalogEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.test.Test
import kotlin.test.assertEquals

/** Exercises the shared settings pickers against an observable routing port. */
class VoiceRoutingRowsUiTest {
    private val ava = RoutingAgentId("agent-ava")
    private val ben = RoutingAgentId("agent-ben")
    private val hello = WakeModelId("hello")
    private val dev = WakeModelId("dev")

    private fun settings(allowsDev: Boolean = false) = FakeRoutingSettings(
        VoiceRoutingState(
            agents = listOf(VoiceRoutingAgent(ava, "Ava"), VoiceRoutingAgent(ben, "Ben")),
            primaryAgentId = ava,
            catalog = listOf(
                WakeCatalogEntry(hello, "Hello there", "0".repeat(64), 1, WakeSensitivity(0.5f), "Apache-2.0", false),
                WakeCatalogEntry(dev, "Test phrase", "1".repeat(64), 1, WakeSensitivity(0.5f), "Non-commercial", true),
            ),
            allowsDevModels = allowsDev,
        ),
    )

    private fun row(key: String) = SettingsSectionTags.ROW_PREFIX + key
    private fun option(row: String, key: String) = SettingsSectionTags.OPTION_PREFIX + row + "-" + key

    @Test
    fun primaryPhraseAndSensitivityPickersUpdateSettings() = runDesktopComposeUiTest(width = 720, height = 700) {
        val settings = settings()
        setContent { MaterialTheme { SettingsSection(SettingsHeader("voice", "Voice")) { VoiceRoutingRows(settings) } } }
        onNodeWithText("Primary agent").assertExists()
        val primary = "voice-routing-primary"
        onNodeWithTag(row(primary)).performClick()
        onNodeWithTag(option(primary, ben.value)).performClick()
        runOnIdle { assertEquals(ben, settings.state.value.primaryAgentId) }

        onNodeWithText("Wake phrase for Ava").assertExists()
        onNodeWithText("Wake phrase for Ben").assertExists()
        val phrase = "voice-routing-phrase-${ben.value}"
        onNodeWithTag(row(phrase)).performClick()
        onNodeWithTag(option(phrase, dev.value)).assertDoesNotExist()
        onNodeWithTag(option(phrase, hello.value)).performClick()
        runOnIdle { assertEquals(mapOf(ben to hello), settings.state.value.wakeAssignments) }

        val sensitivity = "voice-routing-sensitivity-${hello.value}"
        onNodeWithTag(row(sensitivity)).performClick()
        onNodeWithTag(option(sensitivity, "0.75")).performClick()
        runOnIdle { assertEquals(mapOf(hello to WakeSensitivity(0.75f)), settings.state.value.sensitivities) }
    }

    @Test
    fun allowedBuildLabelsRestrictedPhrase() = runDesktopComposeUiTest(width = 720, height = 700) {
        val settings = settings(allowsDev = true)
        setContent { MaterialTheme { SettingsSection(SettingsHeader("voice", "Voice")) { VoiceRoutingRows(settings) } } }
        onNodeWithTag(row("voice-routing-phrase-${ava.value}")).performClick()
        onNodeWithText("Test phrase (Development only · non-commercial)").assertExists()
    }
}

private class FakeRoutingSettings(initial: VoiceRoutingState) : VoiceRoutingSettings {
    override val state = MutableStateFlow(initial)

    override suspend fun setPrimaryAgent(agentId: RoutingAgentId) {
        state.update { it.copy(primaryAgentId = agentId) }
    }

    override suspend fun assign(agentId: RoutingAgentId, modelId: WakeModelId?) {
        state.update {
            val remaining = it.wakeAssignments.filterValues { assigned -> assigned != modelId } - agentId
            it.copy(wakeAssignments = if (modelId == null) remaining else remaining + (agentId to modelId))
        }
    }

    override suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?) {
        state.update {
            val remaining = it.sensitivities - modelId
            it.copy(sensitivities = if (sensitivity == null) remaining else remaining + (modelId to sensitivity))
        }
    }
}
