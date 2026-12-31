package ca.oculair.baken.ui.pairing.journey

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.pairing.journey.device.DevicePath
import ca.oculair.baken.data.pairing.journey.device.DeviceStage
import ca.oculair.baken.data.pairing.journey.FirstAgentJourney
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun DeviceOffer(agent: FirstAgentJourney, local: SetUpModels, path: DevicePath, models: List<SetUpModel>) {
    val stage by path.stage.collectAsState()
    val scope = rememberCoroutineScope()
    val active = models.find { it.id == path.pending?.id }
    val capacity = local.capacity
    val choices = capacity?.options(models) ?: models
    val start: (SetUpModel) -> Unit = { model ->
        path.request(model, local.metered())
        if (path.stage.value == DeviceStage.TRANSFER && model.state != SetUpModel.State.Ready) local.downloadOnWifi(model)
    }
    when {
        active != null -> ActiveModel(active, path, local, agent, start)
        capacity != null && choices.none { capacity.missing(it) == 0L } -> {
            val missing = models.filter(capacity::runnable).minOfOrNull(capacity::missing)
            Heading(Copy(missing?.let { DeviceText.space(gb(it, true)) } ?: DeviceText.MEMORY))
            PrimaryAction(Action(FirstOpenStrings.PROVIDER, "device_provider") { scope.launch { agent.listProviders() } })
        }
        stage == DeviceStage.CHOICES -> choices.forEach { model ->
            val missing = capacity?.missing(model) ?: 0L
            if (missing > 0L) Hint("${model.name} · ${DeviceText.space(gb(missing, true))}")
            else SecondaryAction(Action("${model.name} · ${gb(model.sizeBytes)}", model.id) { start(model) })
        }
        else -> {
            val model = choices.first()
            Heading(Copy(model.name, DeviceText.recommended(gb(model.sizeBytes))))
            capacity?.let { Hint(DeviceText.free(gb(it.free))) }
            val label = if (model.state == SetUpModel.State.Ready) FirstOpenStrings.USE_MODEL else DeviceText.DOWNLOAD
            PrimaryAction(Action(label, "first_open_model_${model.id}-download") { start(model) })
            if (choices.size > 1) QuietAction(Action(DeviceText.CHOOSE, "device_choose", onClick = path::choose))
        }
    }
}

@Composable
private fun ActiveModel(model: SetUpModel, path: DevicePath, local: SetUpModels, agent: FirstAgentJourney, start: (SetUpModel) -> Unit) {
    Heading(Copy(model.name, gb(model.sizeBytes)))
    when (path.stage.value) {
        DeviceStage.DATA -> {
            if ((model.state as? SetUpModel.State.Failed)?.message == "wifi_lost") Hint("Wi-Fi disconnected. Download stopped.")
            PrimaryAction(Action(DeviceText.WAIT, "device_wait", onClick = path::waitForWifi))
            SecondaryAction(Action(DeviceText.MOBILE, "device_mobile") {
                path.request(model, false)
                local.download(model)
            })
        }
        DeviceStage.WAITING -> {
            Hint(DeviceText.WAITING)
            LaunchedEffect(path) {
                while (local.metered()) delay(2.seconds)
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
            Hint(DeviceText.failure(state.message))
            PrimaryAction(Action(FirstOpenStrings.RETRY, "device_retry") { start(model) })
        }
        else -> {
            val percent = (((state as? SetUpModel.State.Downloading)?.fraction ?: 0f) * 100).toInt()
            Hint(if (percent >= 100) DeviceText.CHECKING else "$percent%")
            QuietAction(Action(DeviceText.CANCEL, "device_cancel", onClick = cancel))
        }
    }
}

private fun gb(bytes: Long, roundUp: Boolean = false): String {
    val tenths = bytes / 100_000_000.0
    val value = if (roundUp) kotlin.math.ceil(tenths).toLong() else tenths.roundToLong()
    return "${value / 10}.${value % 10} GB"
}
