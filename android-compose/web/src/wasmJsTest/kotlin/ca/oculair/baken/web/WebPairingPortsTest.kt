package ca.oculair.baken.web

import androidx.compose.runtime.mutableStateOf
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.web.data.WebPairedHostStore
import ca.oculair.baken.web.data.WebSettingsStore
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The browser draws a freshly minted invite as a QR grid with the portable encoder. */
class WebPairingPortsTest {
    @Test
    fun theBrowserDrawsTheInviteAsAQrGrid() {
        val config = LettaConfig(id = "default", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "", accessToken = null)
        val hostStore = WebPairedHostStore(mutableStateOf(config), WebSettingsStore(InMemorySecureSettingsStore()))
        val ports = WebPairingPorts(WebBackend(config), ShellWorkspaceState(), hostStore, adminRpc = null, scope = TestScope())

        val grid = assertNotNull(ports.qrEncoder.encode("baken://pair?qr=letta-qr-v1.x"))
        assertTrue(grid.size >= 21, "a QR grid is at least version 1 (21x21), was ${grid.size}")
    }
}
