package ca.oculair.baken.ui.pairing.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.isIrohBackendUrl
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.join.BrowserIdentityUnavailable
import ca.oculair.baken.data.pairing.join.browserDisplayName
import ca.oculair.baken.data.pairing.join.machine.BrowserJoin
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.qr.PortableQrEncoder
import ca.oculair.baken.ui.pairing.BrowserJoinActions
import ca.oculair.baken.ui.pairing.BrowserJoinCard
import ca.oculair.baken.ui.pairing.JoinStrings
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** Platform services needed to show and complete browser sign-in. */
interface BrowserSignInBinding {
    val userAgent: String
    fun randomBytes(count: Int): ByteArray
    suspend fun listen(): ca.oculair.baken.data.pairing.join.JoinListener
}

/** Show browser sign-in before the workspace until a host is paired or a pairing link is requested. */
@Composable
fun BrowserSignInGate(
    serverUrl: String,
    hosts: PairedHostStore,
    binding: BrowserSignInBinding,
    navigator: ShellWorkspaceNavigator,
    workspace: @Composable () -> Unit,
) {
    var pairingByLink by remember { mutableStateOf(false) }
    if (!isIrohBackendUrl(serverUrl) && !pairingByLink) {
        BrowserSignInPage(hosts, binding, onUseLink = {
            pairingByLink = true
            navigator.navigate(ShellDestination.Settings(ShellSettingsSection.Pairing))
        })
    } else {
        workspace()
    }
}

/** Sign in by QR, or leave for the workspace to use a pairing link. */
@Composable
private fun BrowserSignInPage(hosts: PairedHostStore, binding: BrowserSignInBinding, onUseLink: () -> Unit) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    val join = remember(hosts, binding, attempt) {
        BrowserJoin(
            listen = binding::listen,
            // A production listener commits its own verified admission. A raw listener cannot save a backend.
            onAdmitted = { error("Browser sign-in has no pairing session") },
            displayName = browserDisplayName(binding.userAgent),
            randomBytes = binding::randomBytes,
            nowSec = { Clock.System.now().epochSeconds },
        )
    }
    var problem by remember(join) { mutableStateOf<String?>(null) }
    LaunchedEffect(join) {
        try {
            join.run()
        } catch (e: CancellationException) {
            throw e
        } catch (_: BrowserIdentityUnavailable) {
            problem = JoinStrings.BROWSER_NO_IDENTITY
        } catch (_: Exception) {
            problem = JoinStrings.BROWSER_NOT_READY
        }
    }
    val state by join.state.collectAsState()
    val link = join.link.takeIf { state != null }
    val qr = remember(link) { link?.let { runCatching { PortableQrEncoder.encode(it) }.getOrNull() } }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(LettaDimens.Space.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
            ) {
                BrowserJoinCard(
                    state = state,
                    link = link,
                    qr = qr,
                    actions = BrowserJoinActions(onCodesDiffer = { scope.launch { join.codesDiffer() } }, onNewCode = { attempt++ }),
                    problem = problem,
                )
                TextButton(onClick = onUseLink) { Text(JoinStrings.USE_PAIRING_LINK) }
            }
        }
    }
}
