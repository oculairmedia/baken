package ca.oculair.baken.ui.chat.taskslots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf

internal val LocalComposerSubagents = compositionLocalOf { emptyList<ComposerTaskRow>() }

/** Makes these rows available to the composer in [content]. */
@Composable
internal fun ProvideComposerTaskRows(rows: List<ComposerTaskRow>, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalComposerSubagents provides rows, content = content)
