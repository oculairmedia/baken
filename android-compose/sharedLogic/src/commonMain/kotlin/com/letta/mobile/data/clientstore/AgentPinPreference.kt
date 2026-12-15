package com.letta.mobile.data.clientstore

import com.letta.mobile.data.pins.shared.AgentPinsState

import com.letta.mobile.data.flow.DerivedStateFlow
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.pins.wire.AgentPinsWire
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.runtime.BackendId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer

/** The host owns the list. Only an explicit local choice persists; an empty choice is not a reset. */
internal class AgentPinPreference(
    backend: BackendId,
    private val settings: SecureSettingsStore,
    private val host: StateFlow<AgentPinsState>,
) {
    private val key = "agentPins.override.v1.${backend.value}"
    private val codec = ListSerializer(AgentId.serializer())
    private val local = MutableStateFlow(readOverride())
    val overridden: StateFlow<Boolean> = DerivedStateFlow(local.map { it != null }) { local.value != null }
    val ids: StateFlow<List<AgentId>> = DerivedStateFlow(
        combine(local, host) { override, remote -> override ?: remote.agentIds },
    ) { local.value ?: host.value.agentIds }

    fun useLocal(agents: List<AgentId>) {
        val selected = agents.distinct()
        require(valid(selected))
        settings.putDurableString(key, LettaJson.persisted.encodeToString(codec, selected))
        local.value = selected
    }

    fun followHost() {
        settings.remove(key)
        check(settings.getString(key) == null) { "Could not reset the local favourite list" }
        local.value = null
    }

    private fun readOverride(): List<AgentId>? = settings.getString(key)?.let { stored ->
        runCatching { LettaJson.persisted.decodeFromString(codec, stored) }.getOrNull()?.takeIf(::valid)
    }

    private fun valid(agents: List<AgentId>): Boolean = agents.size <= AgentPinsWire.MAX_PINS &&
        agents.all { it.value.isNotBlank() && it.value.length <= AgentPinsWire.MAX_ID_CHARS }
}
