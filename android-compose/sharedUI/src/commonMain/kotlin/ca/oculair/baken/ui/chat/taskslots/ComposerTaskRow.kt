package ca.oculair.baken.ui.chat.taskslots

import androidx.compose.runtime.Composable

/** A composer row that can share a stop control with a matching background process. */
internal class ComposerTaskRow(
    /** Stable identity used by the task shelf. */
    val key: String,
    /** Candidate background processes represented by this row. */
    val processIds: Set<String>,
    /** Renders the row with its resolved stop control. */
    val content: @Composable (@Composable () -> Unit) -> Unit,
)
