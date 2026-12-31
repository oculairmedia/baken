package ca.oculair.baken.ui.pairing.journey

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.device_broken
import ca.oculair.baken.sharedui.resources.device_cancel
import ca.oculair.baken.sharedui.resources.device_checking
import ca.oculair.baken.sharedui.resources.device_choose
import ca.oculair.baken.sharedui.resources.device_download
import ca.oculair.baken.sharedui.resources.device_failed
import ca.oculair.baken.sharedui.resources.device_free
import ca.oculair.baken.sharedui.resources.device_help
import ca.oculair.baken.sharedui.resources.device_lost
import ca.oculair.baken.sharedui.resources.device_memory
import ca.oculair.baken.sharedui.resources.device_mobile
import ca.oculair.baken.sharedui.resources.device_recommended
import ca.oculair.baken.sharedui.resources.device_full
import ca.oculair.baken.sharedui.resources.device_needs
import ca.oculair.baken.sharedui.resources.device_recheck
import ca.oculair.baken.sharedui.resources.device_space
import ca.oculair.baken.sharedui.resources.device_storage
import ca.oculair.baken.sharedui.resources.device_wait
import ca.oculair.baken.sharedui.resources.device_waiting
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.pairing.journey.device.DevicePath
import ca.oculair.baken.data.pairing.journey.device.DeviceStage
import ca.oculair.baken.data.pairing.journey.DeviceCapacity
import ca.oculair.baken.data.pairing.journey.FirstAgentJourney
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

@Composable
internal fun DeviceOffer(agent: FirstAgentJourney, local: SetUpModels, path: DevicePath, models: List<SetUpModel>) {
    val stage by path.stage.collectAsState()
    val scope = rememberCoroutineScope()
    val active = models.find { it.id == path.pending?.id }
    // Free space is no state of its own: "Check again" reads it anew.
    var reading by remember { mutableIntStateOf(0) }
    val capacity = key(reading) { local.capacity }
    val choices = capacity?.options(models) ?: models
    val start: (SetUpModel) -> Unit = { model ->
        path.request(model, local.metered())
        if (path.stage.value == DeviceStage.TRANSFER && model.state != SetUpModel.State.Ready) local.downloadOnWifi(model)
    }
    when {
        active != null -> ActiveModel(active, path, local, agent, start)
        capacity != null && choices.none { capacity.missing(it) == 0L } -> {
            choices.firstOrNull()?.let { NoSpace(it, capacity) { reading++ } }
                ?: Heading(Copy(stringResource(Res.string.device_memory)))
            PrimaryAction(Action(FirstOpenStrings.PROVIDER, "device_provider") { scope.launch { agent.listProviders() } })
        }
        stage == DeviceStage.CHOICES -> choices.forEach { model ->
            val missing = capacity?.missing(model) ?: 0L
            if (missing > 0L) Hint("${model.name} · ${stringResource(Res.string.device_space, gb(missing, true))}")
            else SecondaryAction(Action("${model.name} · ${gb(model.sizeBytes)}", model.id) { start(model) })
        }
        else -> {
            val model = choices.first()
            Heading(Copy(model.name, stringResource(Res.string.device_recommended, gb(model.sizeBytes))))
            if (model.name.contains("Gemma")) Hint(stringResource(Res.string.device_help))
            capacity?.let { Hint(stringResource(Res.string.device_free, gb(it.free))) }
            val label = if (model.state == SetUpModel.State.Ready) FirstOpenStrings.USE_MODEL
                else stringResource(Res.string.device_download)
            PrimaryAction(Action(label, "first_open_model_${model.id}-download") { start(model) })
            if (choices.size > 1) QuietAction(Action(stringResource(Res.string.device_choose), "device_choose", onClick = path::choose))
        }
    }
}

@Composable
private fun NoSpace(model: SetUpModel, capacity: DeviceCapacity, again: () -> Unit) {
    val total = gb(capacity.needed(model), true)
    val missing = gb(capacity.missing(model), true)
    Heading(Copy(stringResource(Res.string.device_full), stringResource(Res.string.device_needs, model.name, total, missing)))
    SecondaryAction(Action(stringResource(Res.string.device_recheck), "device_recheck", onClick = again))
}

@Composable
private fun ActiveModel(model: SetUpModel, path: DevicePath, local: SetUpModels, agent: FirstAgentJourney, start: (SetUpModel) -> Unit) {
    Heading(Copy(model.name, gb(model.sizeBytes)))
    val stage by path.stage.collectAsState()
    when (stage) {
        DeviceStage.DATA -> {
            if ((model.state as? SetUpModel.State.Failed)?.message == "wifi_lost") Hint(stringResource(Res.string.device_lost))
            PrimaryAction(Action(stringResource(Res.string.device_wait), "device_wait", onClick = path::waitForWifi))
            SecondaryAction(Action(stringResource(Res.string.device_mobile), "device_mobile") {
                path.request(model, false)
                local.download(model)
            })
        }
        DeviceStage.WAITING -> {
            Hint(stringResource(Res.string.device_waiting))
            QuietAction(Action(stringResource(Res.string.device_mobile), "device_mobile") {
                path.request(model, false)
                local.download(model)
            })
            QuietAction(Action(stringResource(Res.string.device_cancel), "device_cancel") { path.back() })
            LaunchedEffect(path) {
                local.awaitWifi()
                start(model)
            }
        }
        else -> Transfer(model, start, { if (path.consume(model)) agent.select(model) }) { path.back()?.let(local::cancel) }
    }
}

@Composable
private fun Transfer(model: SetUpModel, start: (SetUpModel) -> Unit, ready: () -> Unit, cancel: () -> Unit) {
    when (val state = model.state) {
        SetUpModel.State.Ready -> LaunchedEffect(model.id) { ready() }
        is SetUpModel.State.Failed -> {
            if (state.message == "wifi_lost") {
                LaunchedEffect(model) { start(model) }
                return
            }
            Hint(stringResource(failure(state.message)))
            PrimaryAction(Action(FirstOpenStrings.RETRY, "device_retry") { start(model) })
        }
        else -> {
            val percent = (((state as? SetUpModel.State.Downloading)?.fraction ?: 0f) * 100).toInt()
            Hint(if (percent >= 100) stringResource(Res.string.device_checking) else "$percent%")
            QuietAction(Action(stringResource(Res.string.device_cancel), "device_cancel", onClick = cancel))
        }
    }
}

private fun gb(bytes: Long, roundUp: Boolean = false): String {
    val tenths = bytes / 100_000_000.0
    val value = if (roundUp) kotlin.math.ceil(tenths).toLong() else tenths.roundToLong()
    return "${value / 10}.${value % 10} GB"
}

private fun failure(reason: String) = when {
        reason.contains("checksum", true) || reason.contains("empty", true) -> Res.string.device_broken
        reason.contains("storage", true) || reason.contains("space", true) -> Res.string.device_storage
        else -> Res.string.device_failed
}
