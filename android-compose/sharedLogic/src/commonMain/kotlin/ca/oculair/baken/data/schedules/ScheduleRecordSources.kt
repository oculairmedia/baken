package ca.oculair.baken.data.schedules

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.schedules.leases.Lease

/** Optional shared wrapper record readers for schedule runs and read-only leases. */
data class ScheduleRecordSources(
    /** Loads wrapper run records for the selected agent and schedules. */
    val runHistory: (suspend (AgentId, List<String>) -> List<RunRecord>)? = null,
    /** Loads read-only wrapper leases for the selected agent. */
    val leases: (suspend (AgentId) -> List<Lease>)? = null,
)
