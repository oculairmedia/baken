package com.letta.mobile.ui.chat.taskslots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf

/** A composer row that can share a stop control with a matching background process. */
class ComposerTaskRow(
    /** Stable identity used by the task shelf. */
    val key: String,
    /** Candidate background processes represented by this row. */
    val processIds: Set<String>,
    /** Renders the row with its resolved stop control. */
    val content: @Composable (@Composable () -> Unit) -> Unit,
)

internal val LocalComposerSubagents = compositionLocalOf { emptyList<ComposerTaskRow>() }

/** Makes these rows available to the composer in [content]. */
@Composable
fun ProvideComposerTaskRows(rows: List<ComposerTaskRow>, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalComposerSubagents provides rows, content = content)
