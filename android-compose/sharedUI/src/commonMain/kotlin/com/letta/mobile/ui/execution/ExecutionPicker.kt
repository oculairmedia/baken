package com.letta.mobile.ui.execution

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.letta.mobile.ui.components.picker.LettaPicker
import com.letta.mobile.ui.components.picker.LettaPickerSpec
import com.letta.mobile.ui.components.picker.PickMode
import com.letta.mobile.ui.components.picker.PickerCallbacks
import com.letta.mobile.ui.components.picker.PickerEmpty
import com.letta.mobile.ui.components.picker.PickerItem
import com.letta.mobile.ui.components.picker.PickerLoad
import com.letta.mobile.ui.components.picker.PickerPane
import com.letta.mobile.ui.components.picker.PickerSection
import com.letta.mobile.ui.components.picker.PickerTags
import org.jetbrains.compose.resources.stringResource
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.execution_picker_current
import com.letta.mobile.sharedui.resources.execution_picker_current_device
import com.letta.mobile.sharedui.resources.execution_picker_empty
import com.letta.mobile.sharedui.resources.execution_picker_pending
import com.letta.mobile.sharedui.resources.execution_picker_remote
import com.letta.mobile.sharedui.resources.execution_picker_remote_device
import com.letta.mobile.sharedui.resources.execution_picker_title

/** A confirmed execution holder or a target returned by `node.teleport.targets`. */
@Immutable
data class ExecutionDevice(
    val deviceId: String,
    val name: String?,
    val supported: Boolean,
)

/** Host-owned request state. A refusal keeps the confirmed owner unchanged. */
@Immutable
sealed interface ExecutionPickerStatus {
    data object Ready : ExecutionPickerStatus
    data object Loading : ExecutionPickerStatus
    data class Pending(val deviceId: String) : ExecutionPickerStatus
    data class Refused(val message: String) : ExecutionPickerStatus
}

/**
 * Shared presentation binding for a teleport picker. The host supplies only the confirmed holder and
 * rows from `node.teleport.targets`; this view never invents destinations or updates ownership.
 */
@Stable
class ExecutionPickerBinding(
    current: ExecutionDevice,
    targets: List<ExecutionDevice> = emptyList(),
    status: ExecutionPickerStatus = ExecutionPickerStatus.Loading,
    private val requestMove: (String) -> Unit,
) {
    var current by mutableStateOf(current)
    var targets by mutableStateOf(targets)
    var status by mutableStateOf(status)
    var open by mutableStateOf(false)

    fun request(deviceId: String) {
        // Only a supported target from the most recent host-owned result is eligible to move.
        if (status is ExecutionPickerStatus.Pending || deviceId == current.deviceId) return
        if (targets.none { it.deviceId == deviceId && it.supported }) return
        requestMove(deviceId)
    }
}

object ExecutionPickerTags {
    const val PANE = "execution-picker"
    const val ROW_CURRENT = "execution-picker-current"
    const val ROW_REMOTE_PREFIX = "execution-picker-remote-"
}

@Composable
fun ExecutionPickerHost(binding: ExecutionPickerBinding) {
    if (!binding.open) return
    val currentLabel = stringResource(Res.string.execution_picker_current)
    val remoteLabel = stringResource(Res.string.execution_picker_remote)
    val pendingLabel = stringResource(Res.string.execution_picker_pending)
    val title = stringResource(Res.string.execution_picker_title)
    val remote = binding.targets.filter { it.supported && it.deviceId != binding.current.deviceId }
    val pending = binding.status as? ExecutionPickerStatus.Pending
    val rows = remote.mapIndexed { index, device ->
        PickerItem(
            key = device.deviceId,
            value = device,
            // Device identities are transport details, never user-facing labels.
            title = device.name?.takeIf(String::isNotBlank)
                ?: stringResource(Res.string.execution_picker_remote_device, index + 1),
            trailing = if (pending?.deviceId == device.deviceId) pendingLabel else null,
            testTag = ExecutionPickerTags.ROW_REMOTE_PREFIX + index,
        )
    }
    val sections = buildList {
        add(PickerSection("current", currentLabel, listOf(PickerItem(
            key = binding.current.deviceId,
            value = binding.current,
            title = binding.current.name?.takeIf(String::isNotBlank)
                ?: stringResource(Res.string.execution_picker_current_device),
            testTag = ExecutionPickerTags.ROW_CURRENT,
        ))))
        if (rows.isNotEmpty()) add(PickerSection("remote", remoteLabel, rows))
    }
    val load = when (val status = binding.status) {
        ExecutionPickerStatus.Loading -> PickerLoad.Loading
        is ExecutionPickerStatus.Refused -> PickerLoad.Failed(status.message)
        else -> PickerLoad.Ready
    }
    LettaPicker(
        spec = LettaPickerSpec(
            sections = sections,
            mode = PickMode.Single,
            load = load,
            search = null,
            empty = PickerEmpty(stringResource(Res.string.execution_picker_empty)),
            tags = PickerTags(root = "execution-picker-content"),
        ),
        callbacks = PickerCallbacks(
            onQuery = {},
            onPick = { item -> binding.request(item.value.deviceId) },
            onDismiss = { binding.open = false },
        ),
        pane = PickerPane(title = title, testTag = ExecutionPickerTags.PANE),
    )
}
