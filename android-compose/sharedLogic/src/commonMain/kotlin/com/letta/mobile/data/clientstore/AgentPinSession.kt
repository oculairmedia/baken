package com.letta.mobile.data.clientstore

import com.letta.mobile.data.pins.shared.AgentPinsEditOutcome
import com.letta.mobile.data.pins.shared.SharedAgentPins

import com.letta.mobile.data.flow.DerivedStateFlow
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.objectverbs.ObjectRef
import com.letta.mobile.data.objectverbs.binding.AgentPinSource
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.runtime.BackendId
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

/** One trusted host generation. A local list is never sent to another device. */
class AgentPinSession(
    backend: BackendId,
    settings: SecureSettingsStore,
    private val remote: SharedAgentPins,
) : AgentPinSource {
    override val namespace = backend.value
    private val preference = AgentPinPreference(backend, settings, remote.state)

    /** Null means the host has not yet supplied an authoritative list. */
    override val agents: StateFlow<List<ObjectRef>?> = DerivedStateFlow(
        combine(remote.state, preference.ids, preference.overridden) { _, _, _ -> current() },
        ::current,
    )

    /** Whether edits affect only this device. */
    override val local: StateFlow<Boolean> get() = preference.overridden

    /** Reads on connect and follows host changes, including while locally overridden. */
    override suspend fun run() = remote.run()

    /** Switch to a device list without modifying the host. */
    override fun useLocal(agents: List<ObjectRef>) = preference.useLocal(agents.map(::agentKey))

    /** Immediately reveal the latest confirmed host list. */
    override fun followHost() = preference.followHost()

    /** Apply one edit to its chosen scope; offline server writes are not queued. */
    override suspend fun setPinned(agent: ObjectRef, pinned: Boolean): Boolean {
        val id = agentKey(agent)
        if (!local.value) return remote.setPinned(id, pinned) == AgentPinsEditOutcome.APPLIED
        val ids = preference.ids.value
        preference.useLocal(if (pinned) ids + id else ids - id)
        return true
    }

    /** Retain omitted agents, including those outside the loaded roster. */
    override suspend fun reorder(order: List<ObjectRef>): Boolean {
        val keys = order.map(::agentKey)
        if (!local.value) return remote.reorder(keys) == AgentPinsEditOutcome.APPLIED
        val ids = preference.ids.value
        val first = keys.distinct().filter { it in ids }
        preference.useLocal(first + ids.filterNot { it in first })
        return true
    }

    private fun current(): List<ObjectRef>? =
        (if (local.value) preference.ids.value else remote.state.value.snapshot?.agentIds)?.map { ObjectRef("agent", it.value) }

    private fun agentKey(ref: ObjectRef): AgentId {
        require(ref.kind == "agent" && ref.id.isNotBlank())
        return AgentId(ref.id)
    }
}
