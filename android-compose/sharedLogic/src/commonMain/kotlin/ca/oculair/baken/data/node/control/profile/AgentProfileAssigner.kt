package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One shared model profile available to assign to an agent (`profile/<id>`).
 *
 * @property id the profile identifier without the `profile/` prefix (for example `main`).
 * @property displayName the friendly label shown in the picker.
 * @property localBinding the raw provider/model handle bound on this device, or null when unbound here.
 * @property boundOnHost whether the serving host confirmed its own binding, not the destination’s.
 * @property configuredOnTarget whether the target device has a binding for this profile, or null when unknown.
 */
data class ModelProfileOption(
    val id: String,
    val displayName: String,
    val localBinding: String?,
    val configuredOnTarget: Boolean? = null,
    val boundOnHost: Boolean = false,
) {
    /** The qualified model handle written to the agent record (`profile/<id>`). */
    val qualifiedHandle: String get() = "$PROFILE_PREFIX$id"

    /** Whether this device has a local binding for this profile. */
    val configuredLocally: Boolean get() = !localBinding.isNullOrBlank()
}

/**
 * Read-only context loaded when the person opens "Use a profile for this agent": the agent's current raw handle
 * (preserved untouched until confirmation) and the shared profiles available to choose from.
 */
data class AgentProfileContext(
    val agent: AgentId,
    val currentHandle: String?,
    val profiles: List<ModelProfileOption>,
)

/** What the person chose in the profile sheet when confirming. */
sealed interface ProfileSelection {
    /** Assign an existing shared profile (`profile/<profileId>`). */
    data class Existing(val profileId: String) : ProfileSelection

    /** Create a new shared profile with a local binding, then assign it (`profile/<profileId>`). */
    data class Create(val profileId: String, val displayName: String, val localBinding: String) : ProfileSelection
}

/**
 * Host seam for per-agent profile assignment: loads the agent's current handle and available profiles,
 * and on explicit user confirmation persists any newly created profile and updates the agent via letta-code
 * (`agent.update`, never direct file edits).
 */
interface AgentProfileActions {
    /** False when this session can select exposed profiles but cannot persist new host bindings. */
    val canCreate: Boolean get() = true

    /** Loads the current handle and available profiles for [agent] ahead of moving to [target]. */
    suspend fun loadContext(agent: AgentId, target: CoreNodeId): Result<AgentProfileContext>

    /**
     * Applies [selection] to [agent] via letta-code (`agent.update`), returning the assigned `profile/<id>` handle.
     * Never called unless the user explicitly confirmed.
     */
    suspend fun applyProfile(agent: AgentId, selection: ProfileSelection): Result<String>
}

/** UI state of the per-agent "Use a profile for this agent" sheet. */
data class AgentProfileSheetState(
    val open: Boolean = false,
    val agent: AgentId? = null,
    val target: CoreNodeId? = null,
    val targetName: String = "",
    val loading: Boolean = false,
    val saving: Boolean = false,
    val currentHandle: String? = null,
    val profiles: List<ModelProfileOption> = emptyList(),
    val selectedProfileId: String? = null,
    val creating: Boolean = false,
    val newId: String = "",
    val newName: String = "",
    val newBinding: String = "",
    val error: String? = null,
    val canCreate: Boolean = true,
) {
    /** The validated selection ready to apply, or null while incomplete or invalid. */
    fun selectionOrNull(): ProfileSelection? {
        if (!open) return null
        if (loading) return null
        if (saving) return null
        return if (creating) createSelectionOrNull() else existingSelectionOrNull()
    }

    private fun createSelectionOrNull(): ProfileSelection? {
        if (!canCreate) return null
        val id = newId.trim()
        val binding = newBinding.trim()
        if (!isValidProfileId(id)) return null
        if (binding.isEmpty()) return null
        return ProfileSelection.Create(
            profileId = id,
            displayName = newName.trim().ifEmpty { id },
            localBinding = binding,
        )
    }

    private fun existingSelectionOrNull(): ProfileSelection? =
        selectedProfileId?.trim()?.takeIf(::isValidProfileId)?.let(ProfileSelection::Existing)

    /** Whether the confirm button is enabled. */
    val canConfirm: Boolean get() = selectionOrNull() != null
}

/**
 * State machine for per-agent "Use a profile for this agent": preserves the agent's raw handle until
 * [confirm] succeeds, never substitutes silently, and aborts the move on error.
 */
class AgentProfileAssigner(
    private val actions: AgentProfileActions,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(AgentProfileSheetState())
    private var activeJob: Job? = null

    /** Current state of the sheet. */
    val state: StateFlow<AgentProfileSheetState> = mutableState.asStateFlow()

    /** Opens the sheet for [agent] targeting [target] and loads its current handle and available profiles. */
    fun open(agent: AgentId, target: CoreNodeId, targetName: String) {
        activeJob?.cancel()
        mutableState.value = AgentProfileSheetState(
            open = true,
            agent = agent,
            target = target,
            targetName = targetName,
            loading = true,
            canCreate = actions.canCreate,
        )
        activeJob = scope.launch {
            val outcome = actions.loadContext(agent, target)
            outcome.fold(
                onSuccess = { context ->
                    mutableState.update { current ->
                        if (current.matches(agent, target)) current.loaded(context) else current
                    }
                },
                onFailure = { cause ->
                    if (cause is CancellationException) throw cause
                    mutableState.update { current ->
                        if (!current.matches(agent, target)) return@update current
                        current.copy(
                            loading = false,
                            error = cause.message?.takeIf(String::isNotBlank) ?: "Couldn't load model profiles",
                        )
                    }
                },
            )
        }
    }

    private fun AgentProfileSheetState.matches(selected: AgentId, destination: CoreNodeId): Boolean =
        open && agent == selected && target == destination

    private fun AgentProfileSheetState.loaded(context: AgentProfileContext): AgentProfileSheetState {
        val configured = context.profiles.firstOrNull { it.configuredLocally }
        val fallback = context.profiles.firstOrNull()?.takeIf { canCreate }
        return copy(
            loading = false,
            currentHandle = context.currentHandle,
            profiles = context.profiles,
            selectedProfileId = (configured ?: fallback)?.id,
            creating = canCreate && context.profiles.isEmpty(),
            newBinding = context.currentHandle.orEmpty(),
            error = null,
        )
    }

    /** Selects an existing profile from the loaded options. */
    fun selectExisting(option: ModelProfileOption) {
        mutableState.update { it.copy(creating = false, selectedProfileId = option.id, error = null) }
    }

    /** Switches between picking an existing profile and creating a new one. */
    fun setCreating(creating: Boolean) {
        mutableState.update { it.copy(creating = creating, error = null) }
    }

    /** Updates the draft fields for creating a new profile. */
    fun editCreate(id: String? = null, displayName: String? = null, localBinding: String? = null) {
        mutableState.update { current ->
            current.copy(
                creating = true,
                newId = id ?: current.newId,
                newName = displayName ?: current.newName,
                newBinding = localBinding ?: current.newBinding,
                error = null,
            )
        }
    }

    /** Closes the sheet without changing the agent's raw handle. */
    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        mutableState.value = AgentProfileSheetState()
    }

    /**
     * Confirms the selected or newly created profile, calls [AgentProfileActions.applyProfile], and only on success
     * closes the sheet and invokes [onReadyToMove] with the target node.
     */
    fun confirm(onReadyToMove: (CoreNodeId) -> Unit) {
        val current = mutableState.value
        val agent = current.agent ?: return
        val target = current.target ?: return
        val selection = current.selectionOrNull() ?: return
        activeJob?.cancel()
        mutableState.update { it.copy(saving = true, error = null) }
        activeJob = scope.launch {
            val outcome = actions.applyProfile(agent, selection)
            outcome.fold(
                onSuccess = {
                    mutableState.value = AgentProfileSheetState()
                    onReadyToMove(target)
                },
                onFailure = { cause ->
                    if (cause is CancellationException) throw cause
                    mutableState.update { state ->
                        if (!state.open) return@update state
                        state.copy(
                            saving = false,
                            error = cause.message?.takeIf(String::isNotBlank) ?: "Couldn't update agent profile",
                        )
                    }
                },
            )
        }
    }
}

private const val PROFILE_PREFIX = "profile/"
private val PROFILE_ID_REGEX = Regex("[a-z0-9][a-z0-9._-]{0,63}")

/** Whether [id] is a valid profile identifier (lowercase alphanumeric plus `.`, `_`, `-`, no slashes). */
internal fun isValidProfileId(id: String): Boolean = PROFILE_ID_REGEX.matches(id)
