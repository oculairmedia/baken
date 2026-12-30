package ca.oculair.baken.ui.chat.surface.timeline.placeholder

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private const val SHOW_DELAY_MS = 250L
private const val MIN_VISIBLE_MS = 300L

internal class OpeningTimer {
    var loading by mutableStateOf(false)
    var visible by mutableStateOf(false)
    var holding by mutableStateOf(false)

    suspend fun run() {
        snapshotFlow { loading }.collectLatest { pending ->
            if (pending && !visible) {
                delay(SHOW_DELAY_MS)
                if (!loading) return@collectLatest
                visible = true
                holding = true
            } else if (!pending && !holding) {
                visible = false
            }
        }
    }

    suspend fun hold() {
        snapshotFlow { holding }.collect { started ->
            if (started) {
                delay(MIN_VISIBLE_MS)
                holding = false
                if (!loading) visible = false
            }
        }
    }
}
