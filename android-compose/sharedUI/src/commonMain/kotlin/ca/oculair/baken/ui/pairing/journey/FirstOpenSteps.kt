package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxWidth
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenFailure
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.data.pairing.journey.JoinAccessChoice
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.PairingScanContent

/** What the first-open screens hand back: the person's choices, and the two that do work. */
class FirstOpenActions(
    val send: (FirstOpenEvent) -> Unit,
    /** "The codes are different" while comparing: stops the request. */
    val onCodesDiffer: () -> Unit,
    /** Continue on "Set up Baken here". */
    val onSetUpHere: () -> Unit,
    /** Connect on Advanced, with the server address. */
    val onConnect: (address: String) -> Unit,
    /** "Open settings" when the camera is off. */
    val onOpenSettings: () -> Unit = {},
)

/** What the join card can do. */
class JoinRequestActions(
    val onApprove: (JoinAccessChoice, Set<String>) -> Unit,
    val onNotMe: () -> Unit,
    /** Closes a finished card. */
    val onDone: () -> Unit,
    /** "See devices" after one was added; null where the host has no Devices page to open. */
    val onSeeDevices: (() -> Unit)? = null,
)

/** What a first-open screen draws from besides its step. */
class FirstOpenInputs(
    /** The scan screen (camera, paste, trust prompt) for the two fallbacks: the shared scanner. */
    val scan: PairingScan,
    val nowMs: Long,
    /** The name your other devices will list this one under. */
    val deviceName: String,
    /** Whether "Set up Baken here" can make this device the first one; without it, only Advanced. */
    val canSetUpHere: Boolean = true,
)

/** The screen for [step]: every screen of journey 1, as the prototype draws it. */
@Composable
fun FirstOpenStepScreen(step: FirstOpenStep, inputs: FirstOpenInputs, actions: FirstOpenActions, modifier: Modifier = Modifier) {
    FirstOpenPage(modifier) {
        when (step) {
            FirstOpenStep.Welcome -> Welcome(actions)
            FirstOpenStep.Listening -> Listening(actions)
            is FirstOpenStep.CheckCode -> CheckCode(step, actions)
            FirstOpenStep.YoureIn, FirstOpenStep.Done -> YoureIn(actions)
            FirstOpenStep.ScanCode -> Fallback(FirstOpenStrings.SCAN_TITLE, FirstOpenStrings.SCAN_BODY, inputs, actions)
            FirstOpenStep.PasteLink -> Fallback(FirstOpenStrings.PASTE_TITLE, FirstOpenStrings.PASTE_BODY, inputs, actions)
            FirstOpenStep.SetUpHere -> SetUpHere(inputs, actions)
            FirstOpenStep.Advanced -> Advanced(actions)
            is FirstOpenStep.Failed -> FailureScreen(step.failure, actions)
        }
    }
}

@Composable
private fun ColumnScope.Welcome(actions: FirstOpenActions) {
    Heading(FirstOpenStrings.WELCOME_TITLE, FirstOpenStrings.WELCOME_BODY)
    ChoiceCard(LettaIcons.Link, FirstOpenStrings.ALREADY_USE, FirstOpenStrings.ALREADY_USE_DETAIL, FirstOpenTags.ALREADY_USE) {
        actions.send(FirstOpenEvent.AlreadyUseBaken)
    }
    ChoiceCard(LettaIcons.Sparkles, FirstOpenStrings.SET_UP_HERE, FirstOpenStrings.SET_UP_HERE_DETAIL, FirstOpenTags.SET_UP_HERE) {
        actions.send(FirstOpenEvent.SetUpHere)
    }
}

@Composable
private fun Listening(actions: FirstOpenActions) {
    Heading(FirstOpenStrings.LISTEN_TITLE, FirstOpenStrings.LISTEN_BODY)
    SearchingMark(FirstOpenStrings.LISTENING)
    SecondaryAction(FirstOpenStrings.SCAN_INSTEAD, FirstOpenTags.SCAN_INSTEAD) { actions.send(FirstOpenEvent.ScanInstead) }
    QuietAction(FirstOpenStrings.PASTE_A_LINK, FirstOpenTags.PASTE_INSTEAD) { actions.send(FirstOpenEvent.PasteInstead) }
}

@Composable
private fun CheckCode(step: FirstOpenStep.CheckCode, actions: FirstOpenActions) {
    Heading(FirstOpenStrings.CHECK_TITLE, FirstOpenStrings.CHECK_BODY)
    SixDigits(step.code, FirstOpenTags.CODE)
    Hint(FirstOpenStrings.CHECK_HINT)
    QuietAction(FirstOpenStrings.CODES_DIFFER, FirstOpenTags.CODES_DIFFER, actions.onCodesDiffer)
}

@Composable
private fun YoureIn(actions: FirstOpenActions) {
    ResultMark(ok = true)
    Heading(FirstOpenStrings.YOURE_IN, FirstOpenStrings.YOURE_IN_BODY, centered = true)
    PrimaryAction(FirstOpenStrings.OPEN_AGENTS, FirstOpenTags.OPEN_AGENTS) { actions.send(FirstOpenEvent.OpenAgents) }
}

/** Scan a code or paste a link: the shared scanner, under the prototype's words. */
@Composable
private fun Fallback(title: String, body: String, inputs: FirstOpenInputs, actions: FirstOpenActions) {
    Heading(title, body)
    PairingScanContent(inputs.scan, inputs.nowMs)
    QuietAction(FirstOpenStrings.BACK, FirstOpenTags.BACK) { actions.send(FirstOpenEvent.Back) }
}

@Composable
private fun SetUpHere(inputs: FirstOpenInputs, actions: FirstOpenActions) {
    Heading(FirstOpenStrings.SET_UP_TITLE, FirstOpenStrings.SET_UP_BODY)
    NamedCard(FirstOpenStrings.NAME_DEVICE, inputs.deviceName, FirstOpenTags.DEVICE_NAME)
    if (inputs.canSetUpHere) PrimaryAction(FirstOpenStrings.CONTINUE, FirstOpenTags.CONTINUE, onClick = actions.onSetUpHere)
    QuietAction(FirstOpenStrings.OWN_SERVER, FirstOpenTags.OWN_SERVER) { actions.send(FirstOpenEvent.OwnServer) }
    QuietAction(FirstOpenStrings.BACK, FirstOpenTags.BACK) { actions.send(FirstOpenEvent.Back) }
}

@Composable
private fun Advanced(actions: FirstOpenActions) {
    val address = rememberField()
    Heading(FirstOpenStrings.ADVANCED_TITLE, FirstOpenStrings.ADVANCED_BODY)
    LabelledField(
        FirstOpenStrings.SERVER_ADDRESS, address.text, FirstOpenTags.SERVER_ADDRESS,
        hint = FirstOpenStrings.SERVER_HINT, onChange = address.set,
    )
    PrimaryAction(FirstOpenStrings.CONNECT, FirstOpenTags.CONNECT, enabled = address.text.isNotBlank()) {
        actions.onConnect(address.text.trim())
    }
    QuietAction(FirstOpenStrings.BACK, FirstOpenTags.BACK) { actions.send(FirstOpenEvent.Back) }
}

/** Every failure: what happened in plain words, and one way forward (two doors where the prototype has two). */
@Composable
internal fun FailureScreen(failure: FirstOpenFailure, actions: FirstOpenActions) {
    val copy = FirstOpenStrings.failure(failure)
    ResultMark(ok = false)
    Heading(copy.title, copy.body, centered = true)
    PrimaryAction(copy.action, FirstOpenTags.FAILURE_ACTION) {
        // Camera off: settings; scanning picks up again by itself once the camera is allowed.
        if (failure == FirstOpenFailure.CAMERA_OFF) actions.onOpenSettings() else actions.send(FirstOpenEvent.Forward)
    }
    copy.secondary?.let { second ->
        val event = if (failure == FirstOpenFailure.CAMERA_OFF) FirstOpenEvent.PasteInstead else FirstOpenEvent.ScanInstead
        SecondaryAction(second, FirstOpenTags.FAILURE_SECONDARY) { actions.send(event) }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
