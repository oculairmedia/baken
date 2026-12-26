package ca.oculair.baken.ui.chat.tools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.chat.tools.steps.ToolActivity
import ca.oculair.baken.data.chat.tools.ToolPresenterRegistry
import ca.oculair.baken.data.chat.tools.steps.ToolStepExpansions
import ca.oculair.baken.data.chat.tools.ToolStepLine
import ca.oculair.baken.data.chat.tools.ToolVerb
import ca.oculair.baken.data.chat.tools.bundled.BundledToolPresenters
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.rows_steps_called
import ca.oculair.baken.sharedui.resources.rows_steps_delegated
import ca.oculair.baken.sharedui.resources.rows_steps_drew
import ca.oculair.baken.sharedui.resources.rows_steps_edited
import ca.oculair.baken.sharedui.resources.rows_steps_explored
import ca.oculair.baken.sharedui.resources.rows_steps_fetched
import ca.oculair.baken.sharedui.resources.rows_steps_join
import ca.oculair.baken.sharedui.resources.rows_steps_ran
import ca.oculair.baken.sharedui.resources.rows_steps_remembered
import ca.oculair.baken.sharedui.resources.rows_tool_step_label
import ca.oculair.baken.sharedui.resources.rows_tool_verb_added_to_memory
import ca.oculair.baken.sharedui.resources.rows_tool_verb_called
import ca.oculair.baken.sharedui.resources.rows_tool_verb_composed_canvas
import ca.oculair.baken.sharedui.resources.rows_tool_verb_created_canvas
import ca.oculair.baken.sharedui.resources.rows_tool_verb_delegated
import ca.oculair.baken.sharedui.resources.rows_tool_verb_edited
import ca.oculair.baken.sharedui.resources.rows_tool_verb_edited_canvas
import ca.oculair.baken.sharedui.resources.rows_tool_verb_edited_memory
import ca.oculair.baken.sharedui.resources.rows_tool_verb_fetched
import ca.oculair.baken.sharedui.resources.rows_tool_verb_planned
import ca.oculair.baken.sharedui.resources.rows_tool_verb_ran
import ca.oculair.baken.sharedui.resources.rows_tool_verb_read
import ca.oculair.baken.sharedui.resources.rows_tool_verb_read_canvas
import ca.oculair.baken.sharedui.resources.rows_tool_verb_rewrote_memory
import ca.oculair.baken.sharedui.resources.rows_tool_verb_searched
import ca.oculair.baken.sharedui.resources.rows_tool_verb_stopped
import ca.oculair.baken.sharedui.resources.rows_tool_verb_watching
import ca.oculair.baken.sharedui.resources.rows_tool_verb_updated
import ca.oculair.baken.sharedui.resources.rows_tool_verb_used
import ca.oculair.baken.sharedui.resources.rows_tool_verb_wrote
import ca.oculair.baken.sharedui.resources.rows_tool_verb_wrote_memfs
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The presenters the timeline draws tool calls with: the bundled ones unless a shell adds plugins'. */
val LocalToolPresenters = staticCompositionLocalOf { BundledToolPresenters.registry }

/** [content] drawing tool calls with [registry]. */
@Composable
internal fun ProvideToolPresenters(registry: ToolPresenterRegistry, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalToolPresenters provides registry, content = content)
}

/** What a step line leads with: its verb, followed by its subject when it has one ("Called fetch_issue"). */
@Composable
internal fun ToolStepLine.title(): String {
    val verb = stringResource(verb.resource)
    val subject = subject ?: return verb
    return stringResource(Res.string.rows_tool_step_label, verb, subject)
}

private val ToolVerb.resource: StringResource
    get() = when (this) {
        ToolVerb.Ran -> Res.string.rows_tool_verb_ran
        ToolVerb.Read -> Res.string.rows_tool_verb_read
        ToolVerb.Wrote -> Res.string.rows_tool_verb_wrote
        ToolVerb.Edited -> Res.string.rows_tool_verb_edited
        ToolVerb.Searched -> Res.string.rows_tool_verb_searched
        ToolVerb.Fetched -> Res.string.rows_tool_verb_fetched
        ToolVerb.Delegated -> Res.string.rows_tool_verb_delegated
        ToolVerb.Called -> Res.string.rows_tool_verb_called
        ToolVerb.EditedMemory -> Res.string.rows_tool_verb_edited_memory
        ToolVerb.AddedToMemory -> Res.string.rows_tool_verb_added_to_memory
        ToolVerb.RewroteMemory -> Res.string.rows_tool_verb_rewrote_memory
        ToolVerb.WroteMemfs -> Res.string.rows_tool_verb_wrote_memfs
        ToolVerb.Stopped -> Res.string.rows_tool_verb_stopped
        ToolVerb.Watching -> Res.string.rows_tool_verb_watching
        ToolVerb.Updated -> Res.string.rows_tool_verb_updated
        ToolVerb.Planned -> Res.string.rows_tool_verb_planned
        ToolVerb.Used -> Res.string.rows_tool_verb_used
        ToolVerb.ComposedCanvas -> Res.string.rows_tool_verb_composed_canvas
        ToolVerb.EditedCanvas -> Res.string.rows_tool_verb_edited_canvas
        ToolVerb.ReadCanvas -> Res.string.rows_tool_verb_read_canvas
        ToolVerb.CreatedCanvas -> Res.string.rows_tool_verb_created_canvas
    }

/** Which tool steps the person flipped open or closed; null where no host keeps them (each step then keeps its own). */
internal val LocalToolStepExpansions = staticCompositionLocalOf<ToolStepExpansions?> { null }

/** [content] remembering tool step expansions in [settings], across reloads. */
@Composable
internal fun ProvideToolStepExpansions(settings: SecureSettingsStore, content: @Composable () -> Unit) {
    val expansions = remember(settings) { ToolStepExpansions(settings) }
    CompositionLocalProvider(LocalToolStepExpansions provides expansions, content = content)
}

/** Several steps' label: their [activities] joined in order, its first letter capitalised ("Explored files, ran commands"). */
@Composable
internal fun groupLabel(activities: List<ToolActivity>): String {
    val separator = stringResource(Res.string.rows_steps_join, "", "")
    val phrases = activities.map { stringResource(it.phrase) }
    return phrases.joinToString(separator).replaceFirstChar { it.uppercaseChar() }
}

private val ToolActivity.phrase: StringResource
    get() = when (this) {
        ToolActivity.Explored -> Res.string.rows_steps_explored
        ToolActivity.Ran -> Res.string.rows_steps_ran
        ToolActivity.Edited -> Res.string.rows_steps_edited
        ToolActivity.Fetched -> Res.string.rows_steps_fetched
        ToolActivity.Delegated -> Res.string.rows_steps_delegated
        ToolActivity.Called -> Res.string.rows_steps_called
        ToolActivity.Remembered -> Res.string.rows_steps_remembered
        ToolActivity.Drew -> Res.string.rows_steps_drew
    }
