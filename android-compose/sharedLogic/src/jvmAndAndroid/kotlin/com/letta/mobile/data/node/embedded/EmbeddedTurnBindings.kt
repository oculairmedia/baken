package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CorePlacementGate
import com.letta.mobile.data.node.core.EngineTurnLedger
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.node.placement.refusalFields
import com.letta.mobile.data.runtime.AppServerTurnEngine
import kotlinx.coroutines.Job

/**
 * The shell can start a generation before the host binds its core. Keep only registrations here.
 * The core reads the actual controller leases, including a turn already running when it binds.
 */
internal class EmbeddedTurnBindings(initial: AgentPlacementGate) : AgentPlacementGate {
    private val registrations = mutableMapOf<EngineTurnLedger, AutoCloseable?>()
    private var revision = 0L

    @Volatile
    var gate: AgentPlacementGate = initial
        set(value) {
            synchronized(registrations) {
                if (field === value || value === this) return
                val registry = (value as? CorePlacementGate)?.turnRegistry
                if ((field as? CorePlacementGate)?.turnRegistry !== registry) {
                    for (entry in registrations.entries) {
                        entry.setValue(registry?.install(entry.key))?.close()
                    }
                }
                field = value
                revision++
            }
        }

    override suspend fun admission(agent: AgentId): InputAdmission {
        val (selected, version) = synchronized(registrations) { gate to revision }
        val decision = when (selected) {
            is CorePlacementGate -> selected.embeddedAdmission(agent)
            else -> selected.admission(agent)
        }
        return synchronized(registrations) {
            if (revision == version) decision else InputAdmission.Unavailable
        }
    }

    fun attach(engine: AppServerTurnEngine, generation: Job) {
        val ledger = EngineTurnLedger(engine)
        synchronized(registrations) {
            registrations[ledger] = (gate as? CorePlacementGate)?.turnRegistry?.install(ledger)
        }
        generation.invokeOnCompletion {
            synchronized(registrations) { registrations.remove(ledger)?.close() }
        }
        // The endpoint checks before relay. Check again under the engine lease so quiesce cannot miss a new prompt.
        engine.placementRefusal = { id ->
            val decision = if (generation.isActive) admission(AgentId(id)) else InputAdmission.Unavailable
            if (generation.isActive) decision.refusalFields() else InputAdmission.Unavailable.refusalFields()
        }
    }
}
