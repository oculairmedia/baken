package ca.oculair.baken.data.schedules

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CronTask(
    val id: String,
    @SerialName("agent_id") val agentId: String? = null,
    @SerialName("conversation_id") val conversationId: String? = null,
    val name: String? = null,
    val description: String? = null,
    val cron: String? = null,
    val timezone: String? = null,
    val recurring: Boolean = false,
    val prompt: String? = null,
    /** `active`, `paused`, `completed` or `cancelled` when the backend reports it (see [ca.oculair.baken.data.model.CronTaskStatus]). */
    val status: String? = null,
    /** ISO-8601 instant of the last fire, when the backend records one. */
    @SerialName("last_fired_at") val lastFiredAt: String? = null,
    /** ISO-8601 instant of the last fire the scheduler skipped, when the backend records one. */
    @SerialName("missed_at") val missedAt: String? = null,
    @SerialName("fire_count") val fireCount: Int = 0,
    /** Exact host time for a one-time task; the cron expression alone has no year. */
    @SerialName("scheduled_for") val scheduledFor: String? = null,
)
