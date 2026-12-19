package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.ProjectBugReport

/**
 * Room-backed bug report persistence seam for
 * [ca.oculair.baken.data.repository.CachedBugReportRepository].
 *
 * Production impl: [ca.oculair.baken.data.local.RoomBugReportLocalStore].
 */
interface BugReportLocalStore {
    suspend fun insert(report: ProjectBugReport): Long

    suspend fun getRecentForProject(projectIdentifier: String, limit: Int): List<ProjectBugReport>
}
