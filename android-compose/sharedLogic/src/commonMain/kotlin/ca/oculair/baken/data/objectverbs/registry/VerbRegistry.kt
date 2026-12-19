package ca.oculair.baken.data.objectverbs.registry

import ca.oculair.baken.data.objectverbs.ObjectRef
import ca.oculair.baken.data.objectverbs.ObjectFacets
import ca.oculair.baken.data.objectverbs.ObjectVerb
import ca.oculair.baken.data.objectverbs.ObjectVerbSnapshot
import ca.oculair.baken.data.objectverbs.VerbAvailability
import ca.oculair.baken.data.objectverbs.VerbContext
import ca.oculair.baken.data.objectverbs.VerbContribution
import ca.oculair.baken.data.objectverbs.VerbInvocation
import ca.oculair.baken.data.objectverbs.VerbOutcome
import ca.oculair.baken.data.objectverbs.VerbToggleState
import ca.oculair.baken.data.pins.DevicePinStore
import ca.oculair.baken.data.pins.ScopedObjectRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.booleanOrNull

/** Trusted core contribution; all old mutators and lenses invoke this same pin implementation. */
class CoreVerbProvider(
    private val pins: DevicePinStore,
    private val source: () -> String?,
    private val resolves: (ObjectRef) -> Boolean,
) {
    internal var agentRefs: () -> List<ObjectRef>? = { null }

    fun describe(ref: ObjectRef, context: VerbContext): ObjectVerbSnapshot? {
        if (!pins.hasReadableState) return null
        val scoped = scoped(ref) ?: return null
        val agents = if (ref.kind == "agent") agentRefs() else null
        val facets = agents?.let {
            val index = it.indexOf(ref)
            ObjectFacets(pinned = index >= 0, pinOrder = index.takeIf { it >= 0 })
        } ?: pins.facets(scoped)
        val pinned = facets.pinned == true
        val noun = when (ref.kind) { "agent" -> "agent"; "conversation" -> "chat"; "project" -> "project"; else -> "item" }
        val availability = if (pins.availability.value) VerbAvailability("enabled")
            else VerbAvailability("disabled", "Pin storage is unavailable")
        return ObjectVerbSnapshot(1, ref, context, VerbContribution("core", KINDS), facets, listOf(
            ObjectVerb(PIN, "${if (pinned) "Unpin" else "Pin"} $noun", if (pinned) "pin-off" else "pin",
                availability, VerbToggleState(pinned = pinned)),
        ))
    }

    fun observe(ref: ObjectRef, context: VerbContext): Flow<ObjectVerbSnapshot?> =
        combine(pins.journal, pins.availability) { _, _ -> describe(ref, context) }

    fun invoke(request: VerbInvocation): VerbOutcome {
        if (request.verbId != PIN) return VerbOutcome.Unavailable("Verb provider unavailable")
        val scoped = scoped(request.objectRef) ?: return VerbOutcome.Unavailable("Object or source unavailable")
        if (request.objectRef.kind == "agent" && agentRefs() != null) {
            return VerbOutcome.Unavailable("Use the connected agent pin session")
        }
        val desired = (request.input?.get("pinned") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it.isString }?.booleanOrNull
        return if (desired == null || request.input?.keys != setOf("pinned")) {
            VerbOutcome.InvalidInput(mapOf("pinned" to "Exactly one boolean pinned property is required"))
        } else {
            persist(request, scoped, desired)
        }
    }

    private fun persist(request: VerbInvocation, scoped: ScopedObjectRef, desired: Boolean): VerbOutcome {
        val result = runCatching {
            pins.setPinned(scoped, desired)
            VerbOutcome.Updated(checkNotNull(describe(request.objectRef, request.context)))
        }
        result.exceptionOrNull()?.let { error ->
            if (error is CancellationException || error !is Exception) throw error
        }
        return result.getOrElse { VerbOutcome.Failed("Pin persistence failed", retryable = true) }
    }

    private fun scoped(ref: ObjectRef): ScopedObjectRef? {
        if (ref.kind !in KINDS || ref.id.isBlank()) return null
        if (!resolves(ref)) return null
        val namespace = if (ref.kind == "shortcut") ScopedObjectRef.DEVICE_SOURCE else source() ?: return null
        return ScopedObjectRef(namespace, ref)
    }

    companion object {
        const val PIN = "core.pin"
        val KINDS: Set<String> = setOf("agent", "conversation", "project", "canvas", "shortcut")
    }
}

/** One shared registry. An absent provider degrades to no verbs or facets and cannot mutate pins. */
class VerbRegistry(private val core: CoreVerbProvider?) {
    fun describe(ref: ObjectRef, context: VerbContext): ObjectVerbSnapshot? = core?.describe(ref, context)
    fun invoke(request: VerbInvocation): VerbOutcome = core?.invoke(request) ?: VerbOutcome.Unavailable("Provider unavailable")
}
