@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.notify

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.notify.AttentionPrefs
import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.ui.context.AgentContextCardBinding
import ca.oculair.baken.ui.context.AgentContextCardDeps
import ca.oculair.baken.ui.context.AgentContextCardHost
import ca.oculair.baken.ui.context.AgentContextFocus
import androidx.compose.runtime.CompositionLocalProvider
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.context.AgentContextTags
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** letta-mobile-bzvro.27 (F27): the per-agent mute switch and the global approvals switch. */
class AgentNotificationsSectionUiTest {
    private class FakePrefs(initial: AttentionPrefs = AttentionPrefs()) : AttentionPrefsRepository {
        override val prefs = MutableStateFlow(initial)

        override fun setAgentMuted(agentId: String, muted: Boolean) {
            prefs.update { it.copy(mutedAgentIds = if (muted) it.mutedAgentIds + agentId else it.mutedAgentIds - agentId) }
        }

        override fun setApprovalNotificationsEnabled(enabled: Boolean) {
            prefs.update { it.copy(approvalNotificationsEnabled = enabled) }
        }
    }

    @Test
    fun theSwitchMutesAndUnmutesOnlyThisAgent() = runComposeUiTest {
        val prefs = FakePrefs(AttentionPrefs(mutedAgentIds = setOf("agent-2")))
        setContent { MaterialTheme { AgentNotificationsSection(prefs, agentId = "agent-1") } }

        onNodeWithTag(AgentNotificationsTags.SWITCH).assertIsOn()
        onNodeWithTag(AgentNotificationsTags.CAPTION).assertTextEquals(AgentNotificationsStrings.ON_CAPTION)

        onNodeWithTag(AgentNotificationsTags.SWITCH).performClick()
        assertEquals(setOf("agent-1", "agent-2"), prefs.prefs.value.mutedAgentIds)
        onNodeWithTag(AgentNotificationsTags.SWITCH).assertIsOff()
        onNodeWithTag(AgentNotificationsTags.CAPTION).assertTextEquals(AgentNotificationsStrings.MUTED_CAPTION)

        onNodeWithTag(AgentNotificationsTags.SWITCH).performClick()
        assertEquals(setOf("agent-2"), prefs.prefs.value.mutedAgentIds)
    }

    @Test
    fun theCaptionSaysWhenApprovalsAreOffEverywhere() = runComposeUiTest {
        val prefs = FakePrefs(AttentionPrefs(approvalNotificationsEnabled = false))
        setContent { MaterialTheme { AgentNotificationsSection(prefs, agentId = "agent-1") } }
        onNodeWithTag(AgentNotificationsTags.CAPTION).assertTextEquals(AgentNotificationsStrings.APPROVALS_OFF_CAPTION)
    }

    @Test
    fun theGlobalSwitchTurnsApprovalNotificationsOff() = runComposeUiTest {
        val prefs = FakePrefs()
        setContent { MaterialTheme { ApprovalNotificationsSwitch(prefs) } }
        onNodeWithTag(AgentNotificationsTags.APPROVALS_SWITCH).assertIsOn().performClick()
        assertFalse(prefs.prefs.value.approvalNotificationsEnabled)
        onNodeWithTag(AgentNotificationsTags.APPROVALS_SWITCH).assertIsOff().performClick()
        assertTrue(prefs.prefs.value.approvalNotificationsEnabled)
    }

    @Test
    fun theDrawerCardSheetCarriesTheSwitchWhenTheHostPostsNotifications() = runComposeUiTest {
        val prefs = FakePrefs()
        val deps = AgentContextCardDeps(readings = null, breakdown = null, compaction = null, attention = prefs)
        val focus = AgentContextFocus(
            agentId = "agent-1",
            conversationId = null,
            modelLabel = "Claude Opus",
            modelValue = null,
            effort = null,
            windowTokens = null,
            turnRunning = false,
        )
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLettaHost provides LettaHost.Pointer) {
                    AgentContextCardHost(AgentContextCardBinding(deps, picker = null), focus)
                }
            }
        }
        onNodeWithTag(AgentContextTags.CARD).performClick()
        onNodeWithTag(AgentNotificationsTags.SWITCH).performClick()
        assertEquals(setOf("agent-1"), prefs.prefs.value.mutedAgentIds)
    }
}
