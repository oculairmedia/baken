package ca.oculair.baken.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.objectverbs.ObjectRef
import ca.oculair.baken.data.objectverbs.ObjectVerbSnapshot
import ca.oculair.baken.data.objectverbs.VerbContext
import ca.oculair.baken.data.objectverbs.VerbInvocation
import ca.oculair.baken.data.objectverbs.VerbOutcome
import ca.oculair.baken.data.objectverbs.binding.PinBinding
import ca.oculair.baken.data.objectverbs.registry.CoreVerbProvider
import ca.oculair.baken.data.objectverbs.registry.VerbRegistry
import ca.oculair.baken.ui.icons.LettaIcons
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ca.oculair.baken.ui.components.foundation.LettaMenuItem

/** A lens supplies identity, presentation context and an optional desired pin action. */
typealias ObjectVerbMenus = (ObjectRef, String, Boolean?) -> List<LettaMenuItem>

/** Render supported descriptors; desired state only selects the matching provider action. */
fun ObjectVerbMenus.items(ref: ObjectRef, lens: String, desiredPinState: Boolean? = null): List<LettaMenuItem> =
    invoke(ref, lens, desiredPinState)

/** One shared, source-bound renderer. The registry owns state, labels, availability and mutations. */
internal fun objectVerbMenus(
    pins: PinBinding,
    onOutcome: (VerbOutcome, (() -> Unit)?) -> Unit = { _, _ -> },
): ObjectVerbMenus {
    val registry = pins.registry
    return { ref, lens, desired ->
        val snapshot = registry.describe(ref, VerbContext(lens))
            ?.forRendering(CoreVerbProvider.KINDS, setOf(CoreVerbProvider.PIN))
        snapshot?.menuItems(desired) { invokeObjectVerb(registry, it, onOutcome) }.orEmpty()
    }
}

private fun ObjectVerbSnapshot.menuItems(
    desired: Boolean?,
    invoke: (VerbInvocation) -> Unit,
): List<LettaMenuItem> = verbs.sortedWith(compareBy({ it.order }, { it.id })).mapNotNull { verb ->
    val pinned = verb.toggle?.pinned ?: return@mapNotNull null
    if (desired == pinned) return@mapNotNull null
    val enabled = verb.availability.state == "enabled"
    val request = VerbInvocation(objectRef, verb.id, context, buildJsonObject { put("pinned", !pinned) })
    LettaMenuItem(
        label = verb.label + (verb.availability.reason?.let { " · $it" } ?: ""),
        icon = when (verb.icon) { "pin" -> LettaIcons.Pin; "pin-off" -> LettaIcons.PinOff; else -> null },
        enabled = enabled,
        onClick = { if (enabled) invoke(request) },
    )
}

private fun invokeObjectVerb(registry: VerbRegistry, request: VerbInvocation, onOutcome: (VerbOutcome, (() -> Unit)?) -> Unit) {
    val outcome = registry.invoke(request)
    val retry = if (outcome is VerbOutcome.Failed && outcome.retryable) {
        { invokeObjectVerb(registry, request, onOutcome) }
    } else null
    onOutcome(outcome, retry)
}

/** Every lens in the workspace reads the same trusted binding. Absent owners expose no actions. */
internal val LocalObjectVerbs = staticCompositionLocalOf<ObjectVerbMenus?> { null }

/** Refresh descriptors from confirmed state, and withdraw callbacks when the source changes. */
@Composable
internal fun ProvideObjectVerbs(
    pins: PinBinding?,
    onOutcome: (VerbOutcome, (() -> Unit)?) -> Unit = { _, _ -> },
    content: @Composable () -> Unit,
) {
    val refs = pins?.references?.collectAsState()?.value
    val source = pins?.source?.collectAsState()?.value
    val available = pins?.store?.availability?.collectAsState()?.value
    val session = pins?.agentSession?.collectAsState()?.value
    val agents = session?.agents?.collectAsState()?.value
    val scope = rememberCoroutineScope()
    val menus = remember(pins, refs, source, available, session, agents, onOutcome) {
        pins?.let { connectedMenus(it, scope, onOutcome) }
    }
    CompositionLocalProvider(LocalObjectVerbs provides menus, content = content)
}

internal fun connectedMenus(
    pins: PinBinding,
    scope: CoroutineScope,
    onOutcome: (VerbOutcome, (() -> Unit)?) -> Unit,
): ObjectVerbMenus {
    val ordinary = objectVerbMenus(pins, onOutcome)
    val session = pins.agentSession.value ?: return ordinary
    val registry = pins.registry
    return { ref, lens, desired ->
        if (ref.kind != "agent" || session.agents.value == null) {
            ordinary(ref, lens, desired)
        } else {
            val snapshot = registry.describe(ref, VerbContext(lens))
            snapshot?.menuItems(desired) { request ->
                scope.launch {
                    val current = pins.agentSession.value === session && pins.source.value == session.namespace
                    if (!current) return@launch
                    val result = runCatching { session.setPinned(ref, snapshot.facets.pinned != true) }
                    (result.exceptionOrNull() as? CancellationException)?.let { throw it }
                    val updated = registry.describe(ref, request.context) ?: return@launch
                    val outcome = if (result.getOrNull() == true) VerbOutcome.Updated(updated)
                    else VerbOutcome.Failed("Could not update pinned agents. Check your connection and try again.")
                    onOutcome(outcome, null)
                }
            }.orEmpty()
        }
    }
}
