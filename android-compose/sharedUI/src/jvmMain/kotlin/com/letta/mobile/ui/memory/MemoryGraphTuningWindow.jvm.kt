package com.letta.mobile.ui.memory

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.DpSize
import com.letta.mobile.data.memory.graph.MemoryGraphTuning
import com.letta.mobile.data.memory.graph.MemoryGraphTunings
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.text.writePlainText
import com.letta.mobile.ui.window.LocalSecondaryWindowHost
import com.letta.mobile.ui.window.SecondaryWindowSpec
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The dev-only memory graph tuning window: every knob of [MemoryGraphTuning] live against the open
 * Memory graph (one agent's or the fleet's). The desktop opens it only when `MERIDIAN_GRAPH_LOOKDEV=1`,
 * in a window of the host's [LocalSecondaryWindowHost]; closing it ends it for the session. The tuned
 * values persist in [store] (a dev data file) and are loaded back on the next launch; nothing else ever
 * reads that file.
 */
@Composable
fun MemoryGraphTuningWindow(store: Path, tunings: MemoryGraphTunings) {
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(store, tunings) {
        withContext(Dispatchers.IO) { MemoryGraphTuningStore.load(store) }?.let(tunings::set)
        tunings.current.drop(1).collectLatest { tuning ->
            delay(PERSIST_DELAY_MS)
            withContext(Dispatchers.IO) { MemoryGraphTuningStore.save(store, tuning) }
        }
    }
    val windows = LocalSecondaryWindowHost.current ?: return
    if (!visible) return
    val spec = SecondaryWindowSpec(
        title = "Memory graph tuning (dev)",
        size = DpSize(LettaDimens.Pane.wideBreakpoint, LettaDimens.Pane.wideBreakpoint),
    )
    windows.Window(spec, onCloseRequest = { visible = false }) {
        MaterialTheme(colorScheme = darkColorScheme()) {
            Surface(modifier = Modifier.fillMaxSize()) {
                val tuning by tunings.current.collectAsState()
                MemoryGraphTuningPanel(tuning, devActions(tunings, LocalClipboard.current, rememberCoroutineScope()))
            }
        }
    }
}

internal fun devActions(
    tunings: MemoryGraphTunings,
    clipboard: Clipboard,
    scope: CoroutineScope,
): MemoryGraphTuningActions = MemoryGraphTuningActions(
    onChange = tunings::set,
    onReset = tunings::reset,
    onReheat = tunings::reheat,
    onCopy = {
        val source = MemoryGraphTunings.kotlinSource(tunings.current.value)
        scope.launch { clipboard.writePlainText(source) }
    },
)

/** The dev tuning file: JSON in the app's dev data directory. A missing or unreadable file is no tuning. */
internal object MemoryGraphTuningStore {
    fun load(store: Path): MemoryGraphTuning? =
        runCatching { Files.readString(store) }.getOrNull()?.let(MemoryGraphTunings::decode)

    fun save(store: Path, tuning: MemoryGraphTuning) {
        runCatching {
            store.parent?.let { Files.createDirectories(it) }
            Files.writeString(store, MemoryGraphTunings.encode(tuning))
        }
    }
}

private const val PERSIST_DELAY_MS = 300L
