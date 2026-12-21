package ca.oculair.baken.ui.a2ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.a2ui.A2UI_LIST_VIEW_WIDGET_ID
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.data.a2ui.A2uiRenderBudget
import ca.oculair.baken.data.a2ui.A2uiRenderClaim
import ca.oculair.baken.data.a2ui.A2uiSurfaceManager
import ca.oculair.baken.data.a2ui.A2uiSurfaceState
import ca.oculair.baken.data.a2ui.LETTA_SCHEDULE_CARD_WIDGET_ID
import ca.oculair.baken.data.a2ui.LETTA_SCHEDULE_SELECTOR_WIDGET_ID
import ca.oculair.baken.data.model.A2uiComponentId
import ca.oculair.baken.data.model.A2uiSurfaceId
import ca.oculair.baken.data.timeline.timelineLogger

private const val A2UI_LOG_TAG = "A2UI"
private val a2uiLog by lazy { timelineLogger(A2UI_LOG_TAG) }

@Composable
fun A2uiRenderer(
    surfaceId: A2uiSurfaceId,
    surfaceManager: A2uiSurfaceManager,
    modifier: Modifier = Modifier,
    onAction: (A2uiAction) -> Unit = {},
) {
    val surfaces by surfaceManager.surfaces.collectAsState()
    A2uiSurfaceRenderer(
        surface = surfaces[surfaceId.value],
        modifier = modifier,
        onAction = onAction,
    )
}

@Composable
fun A2uiSurfaceRenderer(
    surface: A2uiSurfaceState?,
    modifier: Modifier = Modifier,
    onAction: (A2uiAction) -> Unit = {},
    actionResolutionToken: Int = 0,
) {
    if (surface == null) {
        A2uiSkeletonCard(modifier = modifier.testTag(A2uiTestTags.SURFACE_MISSING))
        return
    }
    if (surface.limitViolation != null) {
        A2uiSurfaceTooLarge(modifier = modifier)
        return
    }

    val root = surface.rootComponentId
        ?.let(surface.components::get)
        ?: surface.components.values.firstOrNull()

    if (root == null) {
        A2uiSkeletonCard(modifier = modifier.testTag(A2uiTestTags.SURFACE_PENDING))
        return
    }

    var pendingActionCount by remember(surface.surfaceId) { mutableStateOf(0) }
    val localStateScope = remember(surface.surfaceId) { A2uiLocalStateScope.root(A2uiSurfaceId(surface.surfaceId)) }
    // letta-mobile-by4vm.3: one budget per surface and component set; nodes claim slots from it.
    val renderBudget = remember(surface.surfaceId, surface.components) { A2uiRenderBudget.forSurface(A2uiSurfaceId(surface.surfaceId)) }
    val submitting = pendingActionCount > 0
    fun updatePendingActionCount(delta: Int) {
        pendingActionCount = (pendingActionCount + delta).coerceAtLeast(0)
    }

    CompositionLocalProvider(
        LocalA2uiLocalState provides localStateScope,
        LocalA2uiRenderBudget provides renderBudget,
    ) {
        val context = A2uiRenderContext(
            surface = surface,
            onAction = onAction,
            surfaceSubmitting = submitting,
            onPendingActionDelta = ::updatePendingActionCount,
            actionResolutionToken = actionResolutionToken,
        )
        context.A2uiComponentNode(root, modifier)
    }
}

internal object A2uiTestTags {
    const val SURFACE_MISSING = "a2ui_surface_missing"
    const val SURFACE_PENDING = "a2ui_surface_pending"
    const val MISSING_COMPONENT = "a2ui_missing_component"
    const val SURFACE_TOO_LARGE = "a2ui_surface_too_large"
    const val RENDER_LIMIT = "a2ui_render_limit"
    const val CHILDREN_TRUNCATED = "a2ui_children_truncated"
    const val LINK_CONFIRM = "a2ui_link_confirm"
    const val MISSING_TEXT = "a2ui_missing_text"
    const val MISSING_IMAGE = "a2ui_missing_image"
    const val TEXT_FIELD = "a2ui_text_field"
    const val DATE_TIME_INPUT = "a2ui_date_time_input"
    const val CHECKBOX = "a2ui_checkbox"
    const val SWITCH = "a2ui_switch"
    const val RADIO = "a2ui_radio"
    const val CHOICE_PICKER = "a2ui_choice_picker"
    const val CHOICE_PICKER_CHIP_OPTION = "a2ui_choice_picker_chip_option"
    const val CHOICE_PICKER_LIST_OPTION = "a2ui_choice_picker_list_option"
    const val SLIDER = "a2ui_slider"
    const val STEPPER = "a2ui_stepper"
    const val STEPPER_DECREMENT = "a2ui_stepper_decrement"
    const val STEPPER_INCREMENT = "a2ui_stepper_increment"
    const val DROPDOWN = "a2ui_dropdown"
    const val CHIP = "a2ui_chip"
    const val FILTER_CHIP = "a2ui_filter_chip"
    const val BADGE = "a2ui_badge"
    const val TABS = "a2ui_tabs"
    const val ACCORDION = "a2ui_accordion"
    const val ICON = "a2ui_icon"
    const val MISSING_ICON = "a2ui_missing_icon"
    const val SCHEDULE_CARD = "a2ui_schedule_card"
    const val SCHEDULE_SELECTOR_INPUT = "a2ui_schedule_selector_input"
    const val DIVIDER = "a2ui_divider"
    const val TOOL_APPROVAL_CARD = "a2ui_tool_approval_card"
    const val TOOL_APPROVAL_SENSITIVE_VALUE = "a2ui_tool_approval_sensitive_value"
    const val TOOL_APPROVAL_COUNTDOWN = "a2ui_tool_approval_countdown"
    const val BUTTON_PROGRESS = "a2ui_button_progress"
    const val LINEAR_PROGRESS = "a2ui_linear_progress"
    const val CIRCULAR_PROGRESS = "a2ui_circular_progress"
    const val LIST_VIEW = "a2ui_list_view"
    const val MODAL = "a2ui_modal"
    const val VIDEO = "a2ui_video"
    const val AUDIO_PLAYER = "a2ui_audio_player"
    const val MEDIA_PLAY_PAUSE = "a2ui_media_play_pause"
}

/** Per-branch render state. Siblings share the parent path; template items replace only their binding scope. */
internal data class A2uiRenderContext(
    val surface: A2uiSurfaceState,
    val onAction: (A2uiAction) -> Unit,
    val surfaceSubmitting: Boolean,
    val onPendingActionDelta: (Int) -> Unit,
    val actionResolutionToken: Int,
    val visited: Set<String> = emptySet(),
    val renderScope: A2uiRenderScope = A2uiRenderScope.Root,
)

@Composable
internal fun A2uiRenderContext.A2uiComponentNode(component: A2uiComponent, modifier: Modifier = Modifier) {
    if (component.id in visited || visited.size > MaxRenderDepth) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }
    if (rememberA2uiRenderClaim(A2uiComponentId(component.id), renderScope) != A2uiRenderClaim.Granted) {
        A2uiRenderLimitPlaceholder(modifier = modifier)
        return
    }
    val parentLocalState = LocalA2uiLocalState.current
    val componentLocalState = remember(parentLocalState, component.id, component.raw["localState"]) {
        parentLocalState?.child(
            componentId = A2uiComponentId(component.id),
            defaults = component.localStateDefaults(),
        )
    }
    val childContext = copy(visited = visited + component.id)
    if (componentLocalState != null) {
        CompositionLocalProvider(LocalA2uiLocalState provides componentLocalState) {
            childContext.A2uiComponentNodeContent(component, modifier)
        }
    } else {
        childContext.A2uiComponentNodeContent(component, modifier)
    }
}

@Composable
private fun A2uiRenderContext.A2uiComponentNodeContent(component: A2uiComponent, modifier: Modifier) {
    androidx.compose.runtime.SideEffect {
        logA2uiRender(A2uiSurfaceId(surface.surfaceId), A2uiComponentId(component.id), component.component)
    }
    when (component.component) {
        "Tabs" -> A2uiTabs(component, modifier)
        "Accordion" -> A2uiAccordion(component, modifier)
        "Modal" -> A2uiModal(component)
        A2UI_LIST_VIEW_WIDGET_ID, "List" -> A2uiListView(component, modifier)
        "Column" -> A2uiColumn(component, modifier)
        "Row" -> A2uiRow(component, modifier)
        "Card" -> A2uiCard(component, modifier)
        "Button" -> A2uiButton(component, modifier)
        LETTA_SCHEDULE_CARD_WIDGET_ID -> A2uiScheduleCard(
            component = component,
            surface = surface,
            modifier = modifier,
            onAction = onAction,
            renderScope = renderScope,
        )
        LETTA_SCHEDULE_SELECTOR_WIDGET_ID -> A2uiScheduleSelectorInput(
            component = component,
            surface = surface,
            modifier = modifier,
            onAction = onAction,
            surfaceSubmitting = surfaceSubmitting,
            renderScope = renderScope,
        )
        "ToolApprovalCard" -> A2uiToolApprovalCard(component = component, surface = surface, modifier = modifier, onAction = onAction)
        else -> A2uiLeaf(component, modifier)
    }
}

@Composable
private fun A2uiRenderContext.A2uiLeaf(component: A2uiComponent, modifier: Modifier) {
    when (component.component) {
        "Text" -> A2uiText(component, modifier)
        "LinearProgress" -> A2uiLinearProgress(component, modifier)
        "CircularProgress" -> A2uiCircularProgress(component, modifier)
        "Badge" -> A2uiBadge(component, modifier)
        "Image" -> A2uiImage(component, modifier)
        "Icon" -> A2uiIcon(component, modifier)
        "Divider" -> A2uiDivider(component = component, modifier = modifier)
        "Video" -> A2uiMedia(component, modifier, A2uiMediaKind.Video)
        "AudioPlayer" -> A2uiMedia(component, modifier, A2uiMediaKind.Audio)
        else -> A2uiInput(component, modifier)
    }
}

@Composable
private fun A2uiRenderContext.A2uiInput(component: A2uiComponent, modifier: Modifier) {
    when (component.component) {
        "TextField" -> A2uiTextField(component, modifier)
        "DateTimeInput" -> A2uiDateTimeInput(component, modifier)
        "Checkbox", "CheckBox" -> A2uiBooleanInput(component, modifier, A2uiBooleanInputKind.Checkbox)
        "Switch" -> A2uiBooleanInput(component, modifier, A2uiBooleanInputKind.Switch)
        "Radio" -> A2uiRadio(component, modifier)
        "ChoicePicker" -> A2uiChoicePicker(component, modifier)
        "Slider" -> A2uiSlider(component, modifier)
        "Stepper" -> A2uiStepper(component, modifier)
        "Dropdown", "Select" -> A2uiDropdown(component, modifier)
        "Chip" -> A2uiChip(component, modifier)
        "FilterChip" -> A2uiFilterChip(component, modifier)
        else -> A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
    }
}

private fun logA2uiRender(surfaceId: A2uiSurfaceId, componentId: A2uiComponentId, componentType: String) {
    if (!a2uiLog.isDebugEnabled) return
    a2uiLog.debug("Render component surfaceId=$surfaceId componentId=$componentId type=$componentType")
}
