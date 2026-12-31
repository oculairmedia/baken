package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxWidth
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenFailure
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.data.pairing.journey.approve.JoinAccessChoice
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.PairingScanContent

/** What the first-open screens hand back: the person's choices, and the two that do work. */
internal class FirstOpenActions(
    val send: (FirstOpenEvent) -> Unit,
    /** "The codes are different" while comparing: stops the request. */
    val onCodesDiffer: () -> Unit,
    /** Continue on "Set up Baken here". */
    val onSetUpHere: () -> Unit,
    /** Connect on Advanced, with the server address. */
    val onConnect: (address: String) -> Unit,
    /** "Open settings" when the camera is off. */
    val onOpenSettings: () -> Unit = {},
    /** On Choose a model: download one, or finish setting up with one that is downloaded. */
    val model: ModelActions = ModelActions(),
)

/** What the model step can do with one model. */
internal class ModelActions(val onDownload: (SetUpModel) -> Unit = {}, val onUse: (SetUpModel) -> Unit = {})

/** What the join card can do. */
internal class JoinRequestActions(
    val onApprove: (JoinAccessChoice, Set<String>) -> Unit,
    val onNotMe: () -> Unit,
    /** Closes a finished card. */
    val onDone: () -> Unit,
    /** "See devices" after one was added; null where the host has no Devices page to open. */
    val onSeeDevices: (() -> Unit)? = null,
    /** Back to the request after "needs an update to pick agents", to choose Everything or Chat only. */
    val onChooseAgain: () -> Unit = {},
)

/** What a first-open screen draws from besides its step. */
internal class FirstOpenInputs(
    /** The scan screen (camera, paste, trust prompt) for the two fallbacks: the shared scanner. */
    val scan: PairingScan,
    val nowMs: Long,
    /** The name your other devices will list this one under. */
    val deviceName: String,
    /** Whether "Set up Baken here" can make this device the first one; without it, only Advanced. */
    val canSetUpHere: Boolean = true,
    /** The on-device models to choose from, where setting up here needs one; empty otherwise. */
    val models: List<SetUpModel> = emptyList(),
)

/** The screen for [step]: every screen of journey 1, as the prototype draws it. */
@Composable
internal fun FirstOpenStepScreen(step: FirstOpenStep, inputs: FirstOpenInputs, actions: FirstOpenActions, modifier: Modifier = Modifier) {
    FirstOpenPage(modifier) {
        when (step) {
            FirstOpenStep.Welcome -> Welcome(actions)
            FirstOpenStep.Listening -> Listening(actions)
            is FirstOpenStep.CheckCode -> CheckCode(step, actions)
            is FirstOpenStep.YoureIn -> YoureIn(step, actions)
            FirstOpenStep.Done -> YoureIn(FirstOpenStep.YoureIn(), actions)
            FirstOpenStep.ScanCode -> Fallback(Copy(FirstOpenStrings.SCAN_TITLE, FirstOpenStrings.SCAN_BODY), inputs, actions)
            FirstOpenStep.PasteLink -> Fallback(Copy(FirstOpenStrings.PASTE_TITLE, FirstOpenStrings.PASTE_BODY), inputs, actions)
            FirstOpenStep.BuildAgent, FirstOpenStep.SetUpHere -> SetUpHere(inputs, actions)
            FirstOpenStep.Advanced -> Advanced(actions)
            FirstOpenStep.ChooseModel -> ChooseModel(inputs.models, actions)
            is FirstOpenStep.Failed -> FailureScreen(step.failure, actions)
        }
    }
}

@Composable
private fun ColumnScope.Welcome(actions: FirstOpenActions) {
    Heading(Copy(FirstOpenStrings.WELCOME_TITLE, FirstOpenStrings.WELCOME_BODY))
    ChoiceCard(
        LettaIcons.Link,
        Copy(FirstOpenStrings.ALREADY_USE, FirstOpenStrings.ALREADY_USE_DETAIL),
        actions.event(FirstOpenStrings.ALREADY_USE, FirstOpenTags.ALREADY_USE, FirstOpenEvent.AlreadyUseBaken),
    )
    ChoiceCard(
        LettaIcons.Sparkles,
        Copy(FirstOpenStrings.SET_UP_HERE, FirstOpenStrings.SET_UP_HERE_DETAIL),
        actions.event(FirstOpenStrings.SET_UP_HERE, FirstOpenTags.SET_UP_HERE, FirstOpenEvent.SetUpHere),
    )
}

@Composable
private fun Listening(actions: FirstOpenActions) {
    Heading(Copy(FirstOpenStrings.LISTEN_TITLE, FirstOpenStrings.LISTEN_BODY))
    SearchingMark(Copy(FirstOpenStrings.LISTENING))
    SecondaryAction(actions.event(FirstOpenStrings.SCAN_INSTEAD, FirstOpenTags.SCAN_INSTEAD, FirstOpenEvent.ScanInstead))
    QuietAction(actions.event(FirstOpenStrings.PASTE_A_LINK, FirstOpenTags.PASTE_INSTEAD, FirstOpenEvent.PasteInstead))
}

@Composable
private fun CheckCode(step: FirstOpenStep.CheckCode, actions: FirstOpenActions) {
    Heading(Copy(FirstOpenStrings.CHECK_TITLE, FirstOpenStrings.CHECK_BODY))
    SixDigits(step.code, Modifier.testTag(FirstOpenTags.CODE))
    Hint(FirstOpenStrings.CHECK_HINT)
    PrimaryAction(actions.event("The codes match", "first_open_match", FirstOpenEvent.CodesMatch(step.code)))
    QuietAction(Action(FirstOpenStrings.CODES_DIFFER, FirstOpenTags.CODES_DIFFER, onClick = actions.onCodesDiffer))
}

@Composable
private fun YoureIn(step: FirstOpenStep.YoureIn, actions: FirstOpenActions) {
    ResultMark(ok = true)
    Heading(Copy(FirstOpenStrings.YOURE_IN, FirstOpenStrings.youreIn(step.grant)), centered = true)
    if (step.ignoredLinks > 0) Hint(FirstOpenStrings.ignoredLinks(step.ignoredLinks))
    PrimaryAction(actions.event(FirstOpenStrings.OPEN_AGENTS, FirstOpenTags.OPEN_AGENTS, FirstOpenEvent.OpenAgents))
}

/** Scan a code or paste a link: the shared scanner, under the prototype's words. */
@Composable
private fun Fallback(copy: Copy, inputs: FirstOpenInputs, actions: FirstOpenActions) {
    Heading(copy)
    PairingScanContent(inputs.scan, inputs.nowMs)
    QuietAction(actions.back())
}

@Composable
private fun SetUpHere(inputs: FirstOpenInputs, actions: FirstOpenActions) {
    if (inputs.canSetUpHere) {
        Heading(Copy(FirstOpenStrings.SET_UP_TITLE, FirstOpenStrings.SET_UP_BODY))
        NamedCard(Copy(FirstOpenStrings.NAME_DEVICE, inputs.deviceName), Modifier.testTag(FirstOpenTags.DEVICE_NAME))
        PrimaryAction(Action(FirstOpenStrings.CONTINUE, FirstOpenTags.CONTINUE, onClick = actions.onSetUpHere))
    } else {
        Heading(Copy(FirstOpenStrings.WELCOME_TITLE, FirstOpenStrings.NO_RUNTIME))
        PrimaryAction(actions.event(FirstOpenStrings.ALREADY_USE, FirstOpenTags.ALREADY_USE, FirstOpenEvent.AlreadyUseBaken))
    }
    QuietAction(actions.event(FirstOpenStrings.OWN_SERVER, FirstOpenTags.OWN_SERVER, FirstOpenEvent.OwnServer))
    QuietAction(actions.back())
}

@Composable
private fun Advanced(actions: FirstOpenActions) {
    val address = rememberField()
    Heading(Copy(FirstOpenStrings.ADVANCED_TITLE, FirstOpenStrings.ADVANCED_BODY))
    LabelledField(
        Copy(FirstOpenStrings.SERVER_ADDRESS, FirstOpenStrings.SERVER_HINT),
        address,
        Modifier.testTag(FirstOpenTags.SERVER_ADDRESS),
    )
    PrimaryAction(Action(FirstOpenStrings.CONNECT, FirstOpenTags.CONNECT, enabled = address.text.isNotBlank()) {
        actions.onConnect(address.text.trim())
    })
    QuietAction(actions.back())
}

/** Setting up here needs a model on the device: each model, downloaded or not; finishing needs a downloaded one. */
@Composable
private fun ChooseModel(models: List<SetUpModel>, actions: FirstOpenActions) {
    Heading(Copy(FirstOpenStrings.MODEL_TITLE, FirstOpenStrings.MODEL_BODY))
    if (models.isEmpty()) Hint(FirstOpenStrings.MODEL_NONE)
    models.forEach { model -> ModelRow(model, actions.model) }
    QuietAction(actions.event(FirstOpenStrings.OWN_SERVER, FirstOpenTags.OWN_SERVER, FirstOpenEvent.OwnServer))
    QuietAction(actions.back())
}

@Composable
internal fun ModelRow(model: SetUpModel, actions: ModelActions) {
    val state = model.state
    val tag = FirstOpenTags.MODEL_ROW + model.id
    NamedCard(Copy(model.name, sizeLabel(model.sizeBytes)), Modifier.testTag(tag))
    when (state) {
        SetUpModel.State.Ready -> PrimaryAction(Action(FirstOpenStrings.USE_MODEL, "$tag-use") { actions.onUse(model) })
        is SetUpModel.State.Downloading -> Hint(FirstOpenStrings.DOWNLOADING)
        is SetUpModel.State.Failed -> {
            Hint(state.message)
            SecondaryAction(Action(FirstOpenStrings.DOWNLOAD, "$tag-download") { actions.onDownload(model) })
        }
        SetUpModel.State.NotDownloaded ->
            SecondaryAction(Action(FirstOpenStrings.DOWNLOAD, "$tag-download") { actions.onDownload(model) })
    }
}

private fun sizeLabel(bytes: Long): String {
    val gb = bytes / BYTES_PER_GB
    val tenths = bytes % BYTES_PER_GB * TENTHS / BYTES_PER_GB
    return "$gb.$tenths GB"
}

private const val BYTES_PER_GB = 1_000_000_000L
private const val TENTHS = 10

/** Every failure: what happened in plain words, and one way forward (two doors where the prototype has two). */
@Composable
internal fun FailureScreen(failure: FirstOpenFailure, actions: FirstOpenActions) {
    val copy = FirstOpenStrings.failure(failure)
    ResultMark(ok = false)
    Heading(Copy(copy.title, copy.body), centered = true)
    PrimaryAction(Action(copy.action, FirstOpenTags.FAILURE_ACTION) {
        // Camera off: settings; scanning picks up again by itself once the camera is allowed.
        if (failure == FirstOpenFailure.CAMERA_OFF) actions.onOpenSettings() else actions.send(FirstOpenEvent.Forward)
    })
    copy.secondary?.let { second ->
        val event = if (failure == FirstOpenFailure.CAMERA_OFF) FirstOpenEvent.PasteInstead else FirstOpenEvent.ScanInstead
        SecondaryAction(actions.event(second, FirstOpenTags.FAILURE_SECONDARY, event))
    }
    if (failure == FirstOpenFailure.NOTHING_NEARBY) {
        QuietAction(actions.event(FirstOpenStrings.PASTE_A_LINK, FirstOpenTags.PASTE_INSTEAD, FirstOpenEvent.PasteInstead))
    }
}

/** An action that sends [event] to the journey. */
private fun FirstOpenActions.event(text: String, tag: String, event: FirstOpenEvent) = Action(text, tag) { send(event) }

/** Back, one step. */
private fun FirstOpenActions.back() = event(FirstOpenStrings.BACK, FirstOpenTags.BACK, FirstOpenEvent.Back)

@Composable
internal fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
