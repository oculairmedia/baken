package com.letta.mobile.data.objectverbs.binding

import com.letta.mobile.data.objectverbs.ObjectRef
import com.letta.mobile.data.objectverbs.VerbContext
import com.letta.mobile.data.objectverbs.VerbInvocation
import com.letta.mobile.data.objectverbs.VerbOutcome
import com.letta.mobile.data.objectverbs.registry.CoreVerbProvider
import com.letta.mobile.data.objectverbs.registry.VerbRegistry
import com.letta.mobile.data.pins.DevicePinStore
import com.letta.mobile.data.pins.LegacyPinSources
import com.letta.mobile.data.pins.PinJournal
import com.letta.mobile.data.pins.ScopedObjectRef
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.flow.DerivedStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Session actions exposed to object lenses without a dependency on a particular transport. */
interface AgentPinSource {
    val namespace: String
    val agents: StateFlow<List<ObjectRef>?>
    val local: StateFlow<Boolean>
    suspend fun run()
    fun useLocal(agents: List<ObjectRef>)
    fun followHost()
    suspend fun setPinned(agent: ObjectRef, pinned: Boolean): Boolean
    suspend fun reorder(order: List<ObjectRef>): Boolean
}

/** One trusted session's view of the device store. No legacy entry is assigned to this source. */
class PinBinding(val store: DevicePinStore, val source: StateFlow<String?>) {
    private val owner = MutableStateFlow<AgentPinSource?>(null)

    /** The active host generation for agent pins. Other object kinds always use the device journal. */
    val agentSession = owner.asStateFlow()

    /** Run exactly as long as the shell owns this connection. */
    suspend fun followAgents(session: AgentPinSource) {
        if (session.namespace != source.value) return
        owner.value = session
        try {
            session.run()
        } finally {
            owner.compareAndSet(session, null)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val agentChanges = owner.flatMapLatest { it?.agents ?: flowOf(null) }

    private fun agents(namespace: String?): List<ObjectRef>? =
        owner.value?.takeIf { it.namespace == namespace }?.agents?.value

    val registry: VerbRegistry
        get() {
            val namespace = source.value
            val session = owner.value
            val core = CoreVerbProvider(store, { namespace }) { ref ->
                source.value == namespace && owner.value === session && LegacyPinSources.objectRef("${ref.kind}:${ref.id}") == ref
            }
            core.agentRefs = { agents(namespace) }
            return VerbRegistry(core)
        }
    val references: StateFlow<List<ObjectRef>> = DerivedStateFlow(
        combine(store.journal, source, agentChanges) { journal, namespace, _ -> visible(journal, namespace) },
        { visible(store.journal.value, source.value) },
    )

    fun ids(kind: String): StateFlow<List<String>> = DerivedStateFlow(
        combine(references, source) { refs, _ -> refs.filter { it.kind == kind }.map { it.id } },
        { references.value.filter { it.kind == kind }.map { it.id } },
    )

    fun setPinned(ref: ObjectRef, pinned: Boolean): VerbOutcome = registry.invoke(
        VerbInvocation(ref, CoreVerbProvider.PIN, VerbContext("adapter"), buildJsonObject { put("pinned", pinned) }),
    )

    fun reorder(refs: List<ObjectRef>) = store.reorder(refs.mapNotNull(::scoped))

    fun scoped(ref: ObjectRef): ScopedObjectRef? = when (ref.kind) {
        "shortcut" -> ScopedObjectRef(ScopedObjectRef.DEVICE_SOURCE, ref)
        else -> source.value?.let { ScopedObjectRef(it, ref) }
    }

    private fun visible(journal: PinJournal, namespace: String?): List<ObjectRef> {
        val local = journal.pins.filter { it.source == namespace || it.source == ScopedObjectRef.DEVICE_SOURCE }.map { it.objectRef }
        val remote = agents(namespace) ?: return local
        val remaining = remote.iterator()
        return buildList {
            for (ref in local) {
                if (ref.kind != "agent") add(ref) else if (remaining.hasNext()) add(remaining.next())
            }
            remaining.forEach { add(it) }
        }
    }
}

/**
 * Device settings composition root. Create once per application/tab and pass this facade to every
 * pin adapter. Ownership ends with the settings instance; no process registry retains old devices.
 * All persistence, including confirmed writes, delegates to the real host backing.
 */
class DevicePinSettingsStore(backing: SecureSettingsStore) : SecureSettingsStore by backing {
    internal val pins: DevicePinStore by lazy { DevicePinStore(backing) }
}

/** Attach the pin owner once at the settings composition root; already-owned ports retain identity. */
fun SecureSettingsStore.withDevicePins(): SecureSettingsStore =
    if (this is DevicePinSettingsStore) this else DevicePinSettingsStore(this)

/** Stateless access to the one settings-owned journal; sessions share state, never source bindings. */
object DevicePins {
    fun store(backing: SecureSettingsStore): DevicePinStore {
        val pins = requireNotNull((backing as? DevicePinSettingsStore)?.pins) {
            "Bind the device settings owner with withDevicePins before constructing pin adapters"
        }
        pins.tryImportLegacy(LegacyPinSources.secure(backing, setOf(
            LegacyPinSources.HOME_PRODUCTION, LegacyPinSources.HOME_DEFAULT,
            "conversations.pinned", "projects.pinned", "desktop.projects.pinned",
        )))
        return pins
    }

    fun bind(backing: SecureSettingsStore, source: StateFlow<String?> = MutableStateFlow(null)): PinBinding =
        PinBinding(store(backing), source)
}
