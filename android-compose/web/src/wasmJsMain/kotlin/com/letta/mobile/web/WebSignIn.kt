@file:OptIn(ExperimentalWasmJsInterop::class)

package com.letta.mobile.web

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.pairing.PairedHostStore
import com.letta.mobile.data.pairing.join.machine.BrowserJoin
import com.letta.mobile.qr.PortableQrEncoder
import com.letta.mobile.ui.pairing.BrowserJoinActions
import com.letta.mobile.ui.pairing.BrowserJoinCard
import com.letta.mobile.ui.pairing.JoinStrings
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.web.iroh.BrowserIdentityUnavailable
import com.letta.mobile.web.iroh.IrohWasmJoinListener
import com.letta.mobile.web.iroh.cryptoRandomBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Clock

/**
 * The page a browser with no paired host opens on: its sign-in QR for an already signed-in device to scan.
 * Once that device approves, [hosts] saves the host as this browser's backend and the workspace takes over.
 * [onUseLink] leaves for the workspace, whose Settings take a pairing link instead.
 */
@Composable
internal fun WebSignInPage(hosts: PairedHostStore, onUseLink: () -> Unit) {
    val scope = rememberCoroutineScope()
    val join = remember(hosts) {
        BrowserJoin(
            listen = { IrohWasmJoinListener.bind() },
            onAdmitted = { host -> hosts.saveAndActivate(PairedHost(host.hex, host.hex)) },
            displayName = browserDisplayName(signInNavigator.userAgent),
            randomBytes = ::cryptoRandomBytes,
            nowSec = { Clock.System.now().epochSeconds },
        )
    }
    var attempt by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(join, attempt) {
        problem = null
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

/**
 * A name the approving device shows as a hint ("Chrome on Windows"), from the user agent. Chosen by the
 * browser and so never trusted: the approver compares codes, not names.
 */
internal fun browserDisplayName(userAgent: String): String {
    val browser = BROWSERS.firstOrNull { (token, _) -> userAgent.contains(token) }?.second ?: "Browser"
    val os = SYSTEMS.firstOrNull { (token, _) -> userAgent.contains(token) }?.second
    return if (os == null) browser else "$browser on $os"
}

// Order matters: Edge and Opera also say Chrome; Chrome also says Safari; Android also says Linux.
private val BROWSERS = listOf("Edg/" to "Edge", "OPR/" to "Opera", "Firefox/" to "Firefox", "Chrome/" to "Chrome", "Safari/" to "Safari")
private val SYSTEMS = listOf(
    "Android" to "Android", "iPhone" to "iPhone", "iPad" to "iPad", "Windows" to "Windows",
    "Mac OS X" to "macOS", "CrOS" to "ChromeOS", "Linux" to "Linux",
)

/** The page's `navigator`; only its user agent is read here. */
private external interface SignInNavigator : JsAny {
    val userAgent: String
}

@JsName("navigator")
private external val signInNavigator: SignInNavigator
