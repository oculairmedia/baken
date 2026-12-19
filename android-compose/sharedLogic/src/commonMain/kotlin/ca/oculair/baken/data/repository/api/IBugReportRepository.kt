package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.ProjectBugReport

interface IBugReportRepository {
    suspend fun logBugReport(report: ProjectBugReport): ProjectBugReport
    suspend fun getRecentBugReports(projectIdentifier: String, limit: Int = 5): List<ProjectBugReport>
}
