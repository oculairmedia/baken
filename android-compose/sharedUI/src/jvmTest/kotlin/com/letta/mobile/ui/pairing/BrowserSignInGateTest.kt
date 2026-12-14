@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.pairing

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.pairing.PairedHostStore
import com.letta.mobile.data.pairing.join.JoinListener
import com.letta.mobile.data.shell.SessionShellChatPort
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellSettingsSection
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import com.letta.mobile.ui.pairing.browser.BrowserSignInBinding
import com.letta.mobile.ui.pairing.browser.BrowserSignInGate
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserSignInGateTest {
    @Test
    fun pairingLinkOpensPairingSettingsOnceAndDoesNotReopenAfterLeaving() = runComposeUiTest {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        val navigator = ShellWorkspaceNavigator(workspace, SessionShellChatPort())
        val saves = mutableListOf<PairedHost>()
        val binding = RecordingBinding()
        val recompose = mutableStateOf(0)
        setContent {
            MaterialTheme {
                recompose.value
                BrowserSignInGate("", PairedHostStore { saves.add(it) }, binding, navigator) {
                    androidx.compose.material3.Text(workspace.page.toString())
                }
            }
        }

        onNodeWithText(JoinStrings.USE_PAIRING_LINK).assertExists().performClick()
        assertEquals(PAIRING_PAGE, workspace.page)
        assertEquals(1, binding.listens)
        assertEquals(emptyList(), saves)

        recompose.value++
        waitForIdle()
        assertEquals(PAIRING_PAGE, workspace.page)
        runOnIdle { navigator.navigate(ShellDestination.Chat()) }
        recompose.value++
        waitForIdle()
        assertEquals(ShellDestination.Chat(), workspace.page)
        assertEquals(1, binding.listens)
        assertEquals(emptyList(), saves)
    }

    @Test
    fun configuredIrohStartupBypassesBrowserSignIn() = runComposeUiTest {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        val navigator = ShellWorkspaceNavigator(workspace, SessionShellChatPort())
        val saves = mutableListOf<PairedHost>()
        val binding = RecordingBinding()
        setContent {
            MaterialTheme {
                BrowserSignInGate("iroh://configured", PairedHostStore { saves.add(it) }, binding, navigator) {
                    androidx.compose.material3.Text("workspace")
                }
            }
        }

        onNodeWithText("workspace").assertExists()
        assertEquals(ShellDestination.Chat(), workspace.page)
        onNodeWithText(JoinStrings.USE_PAIRING_LINK).assertDoesNotExist()
        assertEquals(0, binding.listens)
        assertEquals(emptyList(), saves)
    }

    private class RecordingBinding : BrowserSignInBinding {
        var listens = 0
        override val userAgent = "test"
        override fun randomBytes(count: Int): ByteArray = ByteArray(count)
        override suspend fun listen(): JoinListener {
            listens++
            error("listener unavailable")
        }
    }

    private companion object {
        val PAIRING_PAGE = ShellDestination.Settings(ShellSettingsSection.Pairing)
    }
}
