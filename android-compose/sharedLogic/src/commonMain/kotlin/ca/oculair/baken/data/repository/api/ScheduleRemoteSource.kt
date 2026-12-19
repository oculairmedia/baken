package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.backend.AppServerRouteUnavailable
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.model.ScheduleCreateParams
import ca.oculair.baken.data.model.ScheduleListResponse
import ca.oculair.baken.data.model.ScheduledMessage

/**
 * Per-agent scheduled messages a non-App-Server backend would serve. this is
 * the seam for one; there is no production implementation since the Letta REST backend was
 * removed. Iroh hosts serve schedules through
 * [ca.oculair.baken.data.repository.iroh.IrohScheduleRepository].
 * Every call fails unless overridden.
 */
interface ScheduleRemoteSource {
    suspend fun listSchedules(
        agentId: String,
        limit: Int? = null,
        after: String? = null,
    ): ScheduleListResponse = noRoute("listSchedules")

    suspend fun retrieveSchedule(agentId: String, scheduledMessageId: String): ScheduledMessage = noRoute("retrieveSchedule")

    suspend fun createSchedule(agentId: String, params: ScheduleCreateParams): ScheduledMessage = noRoute("createSchedule")

    suspend fun deleteSchedule(agentId: String, scheduledMessageId: String): Unit = noRoute("deleteSchedule")
}

private fun noRoute(operation: String): Nothing =
    throw AppServerRouteUnavailable(SessionRoute.SCHEDULES, "ScheduleRemoteSource.$operation")
