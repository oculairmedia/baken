package ca.oculair.baken.ui.canvas.notes

import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import ca.oculair.baken.ui.text.withSpellingCorrection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.sharedui.resources.canvas_viewer_canvas
import ca.oculair.baken.sharedui.resources.shell_sidebar_more
import ca.oculair.baken.ui.canvas.viewer.LocalViewerBack
import ca.oculair.baken.ui.components.foundation.LettaButtonIcon
import ca.oculair.baken.ui.components.foundation.LettaIconButton
import ca.oculair.baken.ui.host.LettaMenu
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import ca.oculair.baken.ui.text.SpellcheckTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.canvas.notes.NotebookNoteSession
import ca.oculair.baken.data.canvas.notes.NotebookNoteState
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.notebook_note_markdown
import ca.oculair.baken.sharedui.resources.notebook_note_title
import ca.oculair.baken.sharedui.resources.notebook_note_save
import ca.oculair.baken.sharedui.resources.notebook_note_refresh
import ca.oculair.baken.sharedui.resources.notebook_note_discard_reload
import ca.oculair.baken.sharedui.resources.notebook_note_retry
import ca.oculair.baken.sharedui.resources.notebook_note_saving
import ca.oculair.baken.sharedui.resources.notebook_note_loading
import ca.oculair.baken.sharedui.resources.notebook_note_pending
import ca.oculair.baken.sharedui.resources.notebook_note_dirty
import ca.oculair.baken.sharedui.resources.notebook_note_clean
import ca.oculair.baken.sharedui.resources.notebook_note_conflict
import ca.oculair.baken.sharedui.resources.notebook_note_not_found
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import ca.oculair.baken.ui.components.foundation.LettaBusyBar
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Shared explicit-save Markdown editor over one [session]. The keyed composition cancels UI work
 * when that session is removed; hosts must await [NotebookNoteSession.prepareClose] and retain the
 * component when it returns false. This component supplies no host navigation or remote authority.
 */
@Composable
internal fun NotebookNoteEditor(session: NotebookNoteSession, modifier: Modifier = Modifier) {
    NoteEditor(session, modifier, framed = true, operationScope = null)
}

/**
 * Embed the same editor in an owner's page. Supply [operationScope] from that owner when changing
 * presentation can hide the editor; its save must live until the owner's close acknowledgement.
 */
@Composable
internal fun NotebookNoteEditorContent(
    session: NotebookNoteSession,
    modifier: Modifier = Modifier,
    operationScope: CoroutineScope? = null,
) {
    NoteEditor(session, modifier, framed = false, operationScope = operationScope)
}

@Composable
private fun NoteEditor(session: NotebookNoteSession, modifier: Modifier, framed: Boolean, operationScope: CoroutineScope?) {
    key(session) {
        val state by session.state.collectAsState()
        val localScope = rememberCoroutineScope()
        val scope = operationScope ?: localScope
        LaunchedEffect(session) {
            if (session.state.value.baseline == null) session.refresh()
        }
        if (framed) {
            LettaPageScaffold(
                modifier = modifier.testTag("notebook-note-editor"),
                header = { NoteToolbar(session, state, scope) },
            ) { padding -> NoteBody(session, state, Modifier.fillMaxSize().padding(padding)) }
        } else {
            Column(modifier.testTag("notebook-note-editor")) {
                NoteToolbar(session, state, scope)
                NoteBody(session, state, Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun NoteBody(session: NotebookNoteSession, state: NotebookNoteState, modifier: Modifier) {
    Column(modifier.padding(LettaDimens.Space.md)) {
        NoteStatus(state)
        SpellcheckTextField(state.draft, session::edit, enabled = state.baseline != null) {
            // A different field call site would drop the cursor and focus on resize.
            val compact = LocalViewerBack.current != null
            val hint: @Composable () -> Unit = { Text(stringResource(Res.string.notebook_note_markdown)) }
            val binding = rememberNoteField(session, state.draft)
            val field = binding.field
            val scroll = rememberScrollState()
            var focused by remember { mutableStateOf(false) }
            var layout by remember { mutableStateOf<(() -> TextLayoutResult?)?>(null) }
            if (focused) FollowNoteCursor(field, scroll, layout)
            OutlinedTextField(
                state = field,
                scrollState = scroll,
                onTextLayout = { layout = it },
                inputTransformation = binding.input,
                enabled = state.baseline != null,
                label = if (compact) null else { { hint() } },
                placeholder = if (compact) hint else null,
                colors = if (compact) OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                ) else OutlinedTextFieldDefaults.colors(),
                textStyle = LettaTextStyles.monoBody,
                modifier = Modifier.fillMaxSize().onFocusChanged { focused = it.isFocused }.testTag("notebook-note-markdown"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteToolbar(session: NotebookNoteSession, state: NotebookNoteState, scope: CoroutineScope) {
    val back = LocalViewerBack.current
    if (back != null) {
        CompactNoteBar(session, state, scope, back)
        return
    }
    Column(Modifier.fillMaxWidth().padding(LettaDimens.Space.sm)) {
        Text(state.baseline?.title ?: stringResource(Res.string.notebook_note_title), style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
            NoteSaveAction(session, state, scope)
            NoteReloadActions(session, state, scope)
            NotePersistenceAction(session, state, scope)
        }
    }
}

@Composable
private fun NoteSaveAction(session: NotebookNoteSession, state: NotebookNoteState, scope: CoroutineScope) {
    Button(onClick = { scope.launch { session.save() } }, enabled = state.canSave && state.dirty && !state.pendingDurability) {
        Text(stringResource(Res.string.notebook_note_save))
    }
}

@Composable
private fun NoteReloadActions(session: NotebookNoteSession, state: NotebookNoteState, scope: CoroutineScope, dismiss: () -> Unit = {}) {
    TextButton(onClick = { dismiss(); scope.launch { session.refresh() } }, enabled = !state.loading && !state.saving) {
        Text(stringResource(Res.string.notebook_note_refresh))
    }
    TextButton(
        onClick = { dismiss(); scope.launch { session.discardAndReload() } },
        enabled = state.baseline != null && !state.loading && !state.saving,
    ) { Text(stringResource(Res.string.notebook_note_discard_reload)) }
}

@Composable
private fun NotePersistenceAction(session: NotebookNoteSession, state: NotebookNoteState, scope: CoroutineScope) {
    if (state.pendingDurability || state.indeterminateWrite != null) {
        TextButton(onClick = { scope.launch { session.retryPersistence() } }, enabled = !state.saving && !state.loading) {
            Text(stringResource(Res.string.notebook_note_retry))
        }
    }
}

@Composable
private fun NoteStatus(state: NotebookNoteState) {
    val busy = state.loading || state.saving
    if (LocalViewerBack.current == null && busy) LettaBusyBar()
    val status = when {
        state.saving -> Res.string.notebook_note_saving
        state.loading -> Res.string.notebook_note_loading
        state.pendingDurability -> Res.string.notebook_note_pending
        state.dirty -> Res.string.notebook_note_dirty
        state.baseline != null -> Res.string.notebook_note_clean
        else -> null
    }
    status?.let { Text(stringResource(it), style = MaterialTheme.typography.labelMedium) }
    if (state.conflict) {
        Text(stringResource(Res.string.notebook_note_conflict), color = MaterialTheme.colorScheme.error)
    }
    if (state.notFound) Text(stringResource(Res.string.notebook_note_not_found), color = MaterialTheme.colorScheme.error)
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun CompactNoteBar(session: NotebookNoteSession, state: NotebookNoteState, scope: CoroutineScope, back: () -> Unit) {
    val target = LettaControlTokens.minTouchTarget
    Row(Modifier.fillMaxWidth().testTag("note-bar"), verticalAlignment = Alignment.CenterVertically) {
        val canvas = stringResource(Res.string.canvas_viewer_canvas)
        LettaIconButton(LettaButtonIcon(LettaIcons.ArrowBack, canvas, target), back, Modifier.testTag("note-back"))
        Text(
            state.baseline?.title ?: stringResource(Res.string.notebook_note_title),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (state.dirty && !state.saving) NoteSaveAction(session, state, scope)
        Box {
            var open by remember { mutableStateOf(false) }
            val more = stringResource(Res.string.shell_sidebar_more)
            LettaIconButton(LettaButtonIcon(LettaIcons.EllipsisVertical, more, target), { open = true })
            LettaMenu(expanded = open, onDismiss = { open = false }) {
                NoteReloadActions(session, state, scope) { open = false }
                NotePersistenceAction(session, state, scope)
            }
        }
    }
}

private class NoteFieldBinding(private val session: NotebookNoteSession, draft: String) {
    val field = TextFieldState(draft, TextRange.Zero)
    private var mirrored = draft

    // Publish typing (including composing text) before an immediate save or viewer switch.
    val input = InputTransformation {
        if (changes.changeCount != 0) publish(asCharSequence().toString())
    }

    private fun publish(text: String) {
        if (text == mirrored) return
        mirrored = text
        session.edit(text)
    }

    // Undo and redo bypass InputTransformation. Read the current text, not a queued old value.
    suspend fun observe() {
        snapshotFlow { field.text }.collect { publish(field.text.toString()) }
    }

    fun applyReplacement() {
        val latest = session.state.value.draft
        if (latest == mirrored) return
        val corrected = TextFieldValue(field.text.toString(), field.selection).withSpellingCorrection(latest)
        mirrored = latest
        field.edit {
            replace(0, length, latest)
            selection = corrected.selection
        }
        field.undoState.clearHistory()
    }
}

@Composable
private fun rememberNoteField(session: NotebookNoteSession, draft: String): NoteFieldBinding {
    val binding = remember(session) { NoteFieldBinding(session, draft) }
    LaunchedEffect(binding) { binding.observe() }
    LaunchedEffect(binding, draft) { binding.applyReplacement() }
    return binding
}

/** A smaller viewport can hide an unchanged cursor. Don't fight deliberate scrolling. */
@Composable
private fun FollowNoteCursor(field: TextFieldState, scroll: ScrollState, layout: (() -> TextLayoutResult?)?) {
    LaunchedEffect(field, scroll, layout) {
        snapshotFlow { scroll.maxValue }.collect { extent ->
            if (extent <= 0 || extent == Int.MAX_VALUE) return@collect
            val text = layout?.invoke() ?: return@collect
            val cursor = text.getCursorRect(field.selection.end.coerceAtMost(text.layoutInput.text.length))
            val viewport = text.size.height - extent
            val top = cursor.top.toInt()
            val bottom = kotlin.math.ceil(cursor.bottom).toInt()
            when {
                top < scroll.value -> scroll.scrollTo(top)
                bottom > scroll.value + viewport -> scroll.scrollTo(bottom - viewport)
            }
        }
    }
}
