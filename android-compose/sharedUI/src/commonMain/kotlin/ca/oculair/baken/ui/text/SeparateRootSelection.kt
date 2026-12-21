package ca.oculair.baken.ui.text

import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable

/**
 * Content a popup, menu, tooltip, dialog, sheet or window draws in a layout root of its own.
 *
 * Such content still inherits its caller's composition locals, the [SelectionContainer] registrar
 * among them. Text in it would register with a container whose layout lives in another root, and
 * the next mouse press or drag in that container sorts its texts by position across the two roots:
 * Compose throws "layouts are not part of the same hierarchy" and, on desktop, the app exits
 * (letta-mobile-m8qa2). Every shared container wraps what it draws in this, so its text never
 * joins an outer container; text inside that should be selectable gets its own
 * [SelectionContainer] there, as a detail pane's does.
 *
 * [SelectionContainer]: androidx.compose.foundation.text.selection.SelectionContainer
 */
@Composable
internal fun SeparateRootSelection(content: @Composable () -> Unit) {
    DisableSelection(content)
}
