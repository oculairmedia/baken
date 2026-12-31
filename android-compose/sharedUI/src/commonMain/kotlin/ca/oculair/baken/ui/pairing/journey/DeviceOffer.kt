package ca.oculair.baken.ui.pairing.journey

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.device_broken
import ca.oculair.baken.sharedui.resources.device_cancel
import ca.oculair.baken.sharedui.resources.device_checking
import ca.oculair.baken.sharedui.resources.device_choose
import ca.oculair.baken.sharedui.resources.device_download
import ca.oculair.baken.sharedui.resources.device_download_memory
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
import androidx.compose.runtime.rememberUpdatedState
import ca.oculair.baken.data.pairing.journey.agent.SetupPage
import ca.oculair.baken.data.pairing.journey.device.DevicePath
import ca.oculair.baken.data.pairing.journey.device.DeviceStage
import ca.oculair.baken.data.pairing.journey.DeviceCapacity
import ca.oculair.baken.data.pairing.journey.FirstAgentDraft
import ca.oculair.baken.data.pairing.journey.FirstAgentJourney
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import kotlin.math.roundToLong

/** Back belongs to the path only on the device's own models; a provider's models use the same page. */
internal fun DevicePath.isOpenOn(draft: FirstAgentDraft): Boolean =
    draft.page == SetupPage.MODELS && draft.provider == null && stage.value.first != DeviceStage.OFFER

/** One device page's collaborators: they stay the same while the person moves through it. */
private class DeviceActions(
    private val agent: FirstAgentJourney,
    val local: SetUpModels,
    val path: DevicePath,
    /** Runs in the setup screen's scope: this page is gone before the providers have arrived. */
    val connectProvider: () -> Unit,
) {
    private var mobile: String? = null

    fun acceptsWifiLoss(model: SetUpModel) = mobile != model.id

    fun start(model: SetUpModel) {
        mobile = null
        path.request(model, local.metered())
        if (path.stage.value.first == DeviceStage.TRANSFER && model.state != SetUpModel.State.Ready) local.downloadOnWifi(model)
    }

    fun onMobileData(model: SetUpModel) {
        mobile = model.id
        path.request(model, false)
        local.download(model)
    }

    fun use(model: SetUpModel) {
        if (path.consume(model)) agent.select(model)
    }

    fun cancel() {
        path.back()?.let(local::cancel)
    }
}

@Composable
internal fun DeviceOffer(agent: FirstAgentJourney, local: SetUpModels, path: DevicePath, connectProvider: () -> Unit) {
    val models by local.models.collectAsState()
    val (stage, pending) = path.stage.collectAsState().value
    val connect by rememberUpdatedState(connectProvider)
    val actions = remember(agent, local, path) { DeviceActions(agent, local, path) { connect() } }
    // Free space is no state of its own: "Check again" reads it anew.
    var reading by remember { mutableIntStateOf(0) }
    val capacity = key(reading) { local.capacity }
    val choices = capacity?.options(models) ?: models
    val active = models.find { it.id == pending?.id }
    when {
        active != null -> ActiveModel(active, stage, actions)
        capacity != null && choices.none { capacity.missing(it) == 0L } ->
            NothingFits(choices.firstOrNull(), capacity, actions) { reading++ }
        stage == DeviceStage.CHOICES -> choices.forEach { Choice(it, capacity?.missing(it) ?: 0L, actions) }
        else -> Recommendation(choices, capacity, actions)
    }
}

@Composable
private fun Recommendation(choices: List<SetUpModel>, capacity: DeviceCapacity?, actions: DeviceActions) {
    val model = choices.first()
    Heading(Copy(model.name, stringResource(Res.string.device_recommended, gb(model.sizeBytes))))
    if (model.name.contains("Gemma")) Hint(stringResource(Res.string.device_help))
    capacity?.let { Hint(stringResource(Res.string.device_free, gb(it.free))) }
    val label = if (model.state == SetUpModel.State.Ready) FirstOpenStrings.USE_MODEL else stringResource(Res.string.device_download)
    PrimaryAction(Action(label, "first_open_model_${model.id}-download") { actions.start(model) })
    if (choices.size > 1) QuietAction(Action(stringResource(Res.string.device_choose), "device_choose", onClick = actions.path::choose))
}

@Composable
private fun Choice(model: SetUpModel, missing: Long, actions: DeviceActions) {
    if (missing > 0L) Hint("${model.name} · ${stringResource(Res.string.device_space, gb(missing, true))}")
    else SecondaryAction(Action("${model.name} · ${gb(model.sizeBytes)}", model.id) { actions.start(model) })
}

/** [smallest] is the runnable model that lacks the least space; null when the memory is too small for every model. */
@Composable
private fun NothingFits(smallest: SetUpModel?, capacity: DeviceCapacity, actions: DeviceActions, again: () -> Unit) {
    if (smallest == null) {
        Heading(Copy(stringResource(Res.string.device_memory)))
    } else {
        val total = gb(capacity.needed(smallest), true)
        val missing = gb(capacity.missing(smallest), true)
        Heading(Copy(stringResource(Res.string.device_full), stringResource(Res.string.device_needs, smallest.name, total, missing)))
        SecondaryAction(Action(stringResource(Res.string.device_recheck), "device_recheck", onClick = again))
    }
    PrimaryAction(Action(FirstOpenStrings.PROVIDER, "device_provider", onClick = actions.connectProvider))
}

@Composable
private fun ActiveModel(model: SetUpModel, stage: DeviceStage, actions: DeviceActions) {
    Heading(Copy(model.name, gb(model.sizeBytes)))
    val mobile = Action(stringResource(Res.string.device_mobile), "device_mobile") { actions.onMobileData(model) }
    when (stage) {
        DeviceStage.DATA -> {
            if ((model.state as? SetUpModel.State.Failed)?.message == WIFI_LOST) Hint(stringResource(Res.string.device_lost))
            PrimaryAction(Action(stringResource(Res.string.device_wait), "device_wait", onClick = actions.path::waitForWifi))
            SecondaryAction(mobile)
        }
        DeviceStage.WAITING -> {
            Hint(stringResource(Res.string.device_waiting))
            QuietAction(mobile)
            QuietAction(Action(stringResource(Res.string.device_cancel), "device_cancel", onClick = actions::cancel))
            LaunchedEffect(actions) {
                actions.local.awaitWifi()
                actions.start(model)
            }
        }
        else -> Transfer(model, actions)
    }
}

@Composable
private fun Transfer(model: SetUpModel, actions: DeviceActions) {
    when (val state = model.state) {
        SetUpModel.State.Ready -> LaunchedEffect(model.id) { actions.use(model) }
        is SetUpModel.State.Failed -> {
            if (state.message == WIFI_LOST && actions.acceptsWifiLoss(model)) {
                // The restart may fail before "downloading" was ever shown, so the way out stays visible.
                LaunchedEffect(model) { actions.start(model) }
                Hint(stringResource(Res.string.device_lost))
                QuietAction(Action(stringResource(Res.string.device_cancel), "device_cancel", onClick = actions::cancel))
                return
            }
            Hint(stringResource(failure(state.message)))
            PrimaryAction(Action(FirstOpenStrings.RETRY, "device_retry") { actions.start(model) })
        }
        else -> {
            val percent = (((state as? SetUpModel.State.Downloading)?.fraction ?: 0f) * 100).toInt()
            Hint(if (percent >= 100) stringResource(Res.string.device_checking) else "$percent%")
            QuietAction(Action(stringResource(Res.string.device_cancel), "device_cancel", onClick = actions::cancel))
        }
    }
}

private const val WIFI_LOST = "wifi_lost"

private fun gb(bytes: Long, roundUp: Boolean = false): String {
    val tenths = bytes / 100_000_000.0
    val value = if (roundUp) kotlin.math.ceil(tenths).toLong() else tenths.roundToLong()
    return "${value / 10}.${value % 10} GB"
}

private fun failure(reason: String) = when {
    reason.contains("checksum", true) || reason.contains("empty", true) -> Res.string.device_broken
    reason.contains("out of memory", true) -> Res.string.device_download_memory
    reason.contains("storage", true) || reason.contains("space", true) -> Res.string.device_storage
    else -> Res.string.device_failed
}
