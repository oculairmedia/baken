package ca.oculair.baken.ui.window.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.shell.ShellQuitGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Before the workspace mounts (for example during first setup) there are no note viewers. */
internal class DesktopSystemQuit(private val consent: () -> Unit) {
    var workspace: DesktopQuit? = null

    fun request() {
        val active = workspace
        if (active == null) consent() else active.request(system = true)
    }
}

private val LocalDesktopSystemQuit = staticCompositionLocalOf<DesktopSystemQuit?> { null }

/** Pass the cooperative quit callback to the main window before its workspace mounts. */
@Composable
fun DesktopQuitHost(exit: () -> Unit, content: @Composable (onSystemQuit: () -> Unit) -> Unit) {
    val consent = rememberUpdatedState(exit)
    val system = remember { DesktopSystemQuit { consent.value() } }
    CompositionLocalProvider(LocalDesktopSystemQuit provides system) { content(system::request) }
}

/** One UI-thread gate for tray, menu and OS requests. Only explicit Quit can confirm a discard. */
internal class DesktopQuit(
    private val scope: CoroutineScope,
    private val prepare: suspend () -> Boolean,
    private val exit: () -> Unit,
    private val stayOpen: (String) -> Unit,
) {
    private val explicit = ShellQuitGuard { save() }
    private var preparing = false

    fun request(system: Boolean) {
        // Tao treats exitApplication as consent only inside this window's close callback.
        // A suspended save vetoes this attempt. A late exit would bypass other windows' vetoes.
        // Tray and menu callbacks can arrive off the UI thread, so dispatch those normally.
        var inCallback = true
        val start = if (system) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
        scope.launch(start = start) {
            if (preparing) return@launch
            preparing = true
            try {
                val safe = if (system) save() else explicit.requestQuit()
                when {
                    !safe && system -> stayOpen("A note could not be saved. Save or copy it before quitting.")
                    !safe -> stayOpen("A note could not be saved. Save or copy it, or Quit again to discard it.")
                    system && !inCallback -> stayOpen("Notes saved. Quit again to close the app.")
                    else -> exit()
                }
            } finally {
                preparing = false
            }
        }
        inCallback = false
    }

    // A failed write must veto the quit even when a viewer throws instead of returning false.
    private suspend fun save(): Boolean = runCatching { prepare() }.getOrElse { failure ->
        if (failure is CancellationException || failure !is Exception) throw failure
        false
    }
}

/** Keep the gate across recompositions while resolving the current viewer registry on each request. */
@Composable
fun rememberDesktopQuit(prepare: suspend () -> Boolean, exit: () -> Unit, stayOpen: (String) -> Unit): () -> Unit {
    val system = LocalDesktopSystemQuit.current
    val scope = rememberCoroutineScope()
    val save = rememberUpdatedState(prepare)
    val consent = rememberUpdatedState(exit)
    val notice = rememberUpdatedState(stayOpen)
    val gate = remember(scope) { DesktopQuit(scope, { save.value() }, { consent.value() }, { notice.value(it) }) }
    DisposableEffect(system, gate) {
        system?.workspace = gate
        onDispose { if (system != null && system.workspace === gate) system.workspace = null }
    }
    return remember(gate) { { gate.request(system = false) } }
}
