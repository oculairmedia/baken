package ca.oculair.baken.data.repository.api

import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.Run
import ca.oculair.baken.data.model.RunListParams
import ca.oculair.baken.data.model.RunMetrics
import ca.oculair.baken.data.model.Step
import ca.oculair.baken.data.model.UsageStatistics
import kotlinx.coroutines.flow.StateFlow

interface IRunRepository {
    val runs: StateFlow<List<Run>>

    /**
     * False when the active backend cannot serve run messages/usage/metrics or cancel/delete
     * (iroh:// has admin_rpc `run.list`/`run.get`/`step.list` only). Callers hide those
     * affordances instead of calling a route that would fail.
     */
    val supportsRunDetail: Boolean get() = true

    suspend fun refreshRuns(params: RunListParams = RunListParams())
    suspend fun getRecentRuns(limit: Int = 100): List<Run>
    suspend fun getRun(runId: RunId): Run
    suspend fun getRunMessages(runId: RunId): List<LettaMessage>
    suspend fun getRunUsage(runId: RunId): UsageStatistics
    suspend fun getRunMetrics(runId: RunId): RunMetrics
    suspend fun getRunSteps(runId: RunId): List<Step>
    suspend fun cancelRun(run: Run): Run
    suspend fun deleteRun(runId: RunId)
    fun upsertRun(run: Run)
}
