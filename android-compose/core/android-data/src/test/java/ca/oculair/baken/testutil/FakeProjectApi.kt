package ca.oculair.baken.testutil

import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.unavailable
import ca.oculair.baken.data.api.ApiException
import ca.oculair.baken.data.repository.api.ProjectRemoteSource
import ca.oculair.baken.data.model.ProjectCatalog
import ca.oculair.baken.data.model.ProjectSummary
import kotlinx.coroutines.delay

import kotlin.time.Duration.Companion.milliseconds
open class FakeProjectApi : ProjectRemoteSource by unavailable<ProjectRemoteSource>(SessionRoute.PROJECTS) {
    var projects = mutableListOf<ProjectSummary>()
    var shouldFail = false
    var listDelayMillis: Long = 0L
    val calls = mutableListOf<String>()

    override suspend fun listProjects(): ProjectCatalog {
        calls.add("listProjects")
        if (listDelayMillis > 0L) delay(listDelayMillis.milliseconds)
        if (shouldFail) throw ApiException(500, "Server error")
        return ProjectCatalog(total = projects.size, projects = projects.toList())
    }

    override suspend fun getProject(identifier: String): ProjectSummary {
        calls.add("getProject:$identifier")
        if (shouldFail) throw ApiException(500, "Server error")
        return projects.firstOrNull { it.identifier == identifier }
            ?: throw ApiException(404, "Not found")
    }
}
