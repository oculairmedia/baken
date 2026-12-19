package ca.oculair.baken.data.schedules.fleet

import ca.oculair.baken.data.model.ScheduledMessage
import ca.oculair.baken.data.schedules.CronTask

/**
 * One agent's schedules as a fleet read found them: its native schedules (null when its native
 * schedule route is not served) and its cron tasks (null when the session has no cron source).
 */
internal data class AgentScheduleRead(
    val native: List<ScheduledMessage>?,
    val crons: List<CronTask>?,
    val cronFailure: Throwable? = null,
)
