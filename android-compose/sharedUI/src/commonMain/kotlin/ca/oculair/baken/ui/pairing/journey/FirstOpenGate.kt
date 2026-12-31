package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenFailure
import ca.oculair.baken.data.pairing.journey.FirstOpenJourney
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestCard
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestWatcher
import ca.oculair.baken.ui.pairing.CameraAccess
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.ScanCamera
import ca.oculair.baken.ui.pairing.pairingScanActions
import ca.oculair.baken.ui.pairing.rememberTickingNow
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.host.SystemBackHandler
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * Pairing journey 1 in front of the app: a device that has never been set up ([FirstOpenPorts.firstOpen]) opens on
 * Welcome instead of a server-address form, and the app ([content]) takes over once it has joined your Baken, become
 * the first device, or connected to its own server. [camera] is the platform's scanner camera for the "Scan a code"
 * fallback, composed only while the journey shows ([ScanCamera.Unavailable] where there is none: the paste field is
 * the scanner). A null [ports] or a device that is already set up goes straight to [content]. The first [ports] seen
 * is the one the journey keeps.
 */
@Composable
fun FirstOpenGate(
    ports: FirstOpenPorts?,
    camera: @Composable () -> ScanCamera = { ScanCamera.Unavailable },
    content: @Composable () -> Unit,
) {
    val kept = remember { ports }
    var open by remember { mutableStateOf(kept?.firstOpen == true) }
    if (kept == null || !open) {
        content()
        return
    }
    FirstOpenFlow(kept, camera()) { open = false }
}

@Composable
private fun FirstOpenFlow(ports: FirstOpenPorts, camera: ScanCamera, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val journey = remember(ports) { FirstOpenJourney(ports, canScan = camera.access != CameraAccess.UNAVAILABLE) }
    val step by journey.step.collectAsState()
    val link by journey.link.state.collectAsState()
    FirstOpenEffects(journey, step, camera.access, onDone)
    LaunchedEffect(step == FirstOpenStep.ChooseModel) { if (step == FirstOpenStep.ChooseModel) ports.models?.refresh() }
    val scan = PairingScan(
        state = link,
        camera = if (step == FirstOpenStep.PasteLink) ScanCamera.Unavailable else camera,
        actions = pairingScanActions(journey.link, scope) {},
    )
    val inputs = FirstOpenInputs(
        scan = scan,
        nowMs = rememberTickingNow(ports.pairing::nowMs, active = link is PairingState.ConfirmHost),
        deviceName = ports.pairing.deviceName,
        canSetUpHere = ports.canSetUpHere,
        models = ports.models?.models?.collectAsState()?.value.orEmpty(),
    )
    val actions = FirstOpenActions(
        send = journey::send,
        onCodesDiffer = { scope.launch { journey.codesDiffer() } },
        onSetUpHere = { scope.launch { journey.setUpHere() } },
        onConnect = { address -> scope.launch { journey.connect(address) } },
        onOpenSettings = camera.onOpenSettings,
        model = ModelActions(
            onDownload = { ports.models?.download(it) },
            onUse = { model -> scope.launch { journey.setUpWith(model) } },
        ),
    )
    val agent = journey.agent
    if (step == FirstOpenStep.BuildAgent && agent != null) {
        FirstAgentScreen(agent, checkNotNull(ports.firstAgent), ports.models, scope) { journey.send(FirstOpenEvent.Back) }
    } else {
        SystemBackHandler(enabled = step != FirstOpenStep.Welcome) { journey.send(FirstOpenEvent.Back) }
        FirstOpenStepScreen(step, inputs, actions)
    }
}

/** What runs behind the screens: listening, following a link, noticing the camera, and leaving when done. */
@Composable
private fun FirstOpenEffects(journey: FirstOpenJourney, step: FirstOpenStep, camera: CameraAccess, onDone: () -> Unit) {
    // Listening and comparing are one request: leaving Listening for the code must not cancel it.
    val joining = step == FirstOpenStep.Listening || step is FirstOpenStep.CheckCode
    LaunchedEffect(journey, joining) { if (joining) journey.listen() }
    LaunchedEffect(journey) { journey.followLink() }
    LaunchedEffect(journey) { journey.resumeAgent() }
    // A link that opened the app, and any opened again while the journey shows: each taken once, at its trust prompt.
    LaunchedEffect(journey) { journey.linkArrivals.collect { journey.takePendingLink() } }
    LaunchedEffect(journey.agent) {
        journey.agent?.draft?.collect { journey.takePendingLink() }
    }
    LaunchedEffect(step, camera) {
        val cameraOff = (step as? FirstOpenStep.Failed)?.failure == FirstOpenFailure.CAMERA_OFF
        when {
            step == FirstOpenStep.ScanCode && camera == CameraAccess.DENIED -> journey.send(FirstOpenEvent.CameraOff)
            // Back from settings with the camera allowed: scanning again.
            cameraOff && camera == CameraAccess.GRANTED -> journey.send(FirstOpenEvent.Forward)
            step == FirstOpenStep.Done -> onDone()
        }
    }
}

/**
 * The "<device> wants to join" card, shown unprompted at the bottom of the workspace on a device that already has
 * access ([bindings] reach your Baken and it takes nearby joins). It asks for waiting requests in the background, only
 * while connected to such a host, and stays out of the way on a device that may not add others.
 */
@Composable
internal fun JoinRequestOverlay(bindings: InstallAndPairBindings?) {
    val rpc = bindings?.rpc ?: return
    val scope = rememberCoroutineScope()
    val watcher = remember(rpc) {
        JoinRequestWatcher(rpc, elapsedSec = ::monotonicSec, canPickAgents = bindings.nearby.pickAgents)
    }
    // Only a host that takes nearby joins is asked; the host's capabilities arrive once it is connected.
    LaunchedEffect(watcher) {
        bindings.watchJoins?.invoke(watcher) ?: watcher.watch(bindings.nearbyJoins)
    }
    val card by watcher.card.collectAsState()
    if (card == JoinRequestCard.None) return
    Box(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(LettaDimens.Space.lg),
        contentAlignment = Alignment.BottomCenter,
    ) {
        JoinRequestCardView(
            card = card,
            agents = bindings.agents,
            actions = JoinRequestActions(
                onApprove = { choice, agents -> scope.launch { watcher.approve(choice, agents) } },
                onNotMe = { scope.launch { watcher.notMe() } },
                onDone = watcher::close,
                onChooseAgain = watcher::choose,
            ),
        )
    }
}

private val started = TimeSource.Monotonic.markNow()

/** This device's own seconds since start: only compared with itself (never with another device's clock). */
private fun monotonicSec(): Long = started.elapsedNow().inWholeSeconds
