package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.retry_older_chats
import kotlin.coroutines.cancellation.CancellationException
import org.jetbrains.compose.resources.stringResource

/** Composed only at the tail of a lazy fleet list. A failed cursor waits for an explicit retry. */
@Composable
internal fun RecentPageEnd(home: HomePageController, count: Int) {
    var failed by remember(home, count) { mutableStateOf(false) }
    var loading by remember(home, count) { mutableStateOf(true) }
    var step by remember(home, count) { mutableStateOf(0) }
    LaunchedEffect(home, count, failed, step) {
        if (failed) return@LaunchedEffect
        loading = true
        try {
            if (readRecentStep { home.advancePastDuplicates(count) }) {
                step++
                return@LaunchedEffect
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
        loading = false
    }
    if (loading) LinearProgressIndicator()
    if (failed) TextButton(onClick = { failed = false }) {
        Text(stringResource(Res.string.retry_older_chats))
    }
}

/** The host cursor, not a changed row count, permits the next step through duplicate-only pages. */
internal suspend fun readRecentStep(advance: suspend () -> Boolean): Boolean {
    repeat(3) { if (!advance()) return false }
    return true
}

private suspend fun HomePageController.advancePastDuplicates(count: Int): Boolean {
    if (!nextRecent()) return false
    androidx.compose.runtime.withFrameNanos { }
    return state.value.fleet.recent.size == count
}
