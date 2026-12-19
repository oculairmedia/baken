package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.BeadsRemoteProvisionResponse
import ca.oculair.baken.data.model.BeadsRemoteStatus
import ca.oculair.baken.data.model.ProjectCatalog
import ca.oculair.baken.data.model.ProjectSummary
import kotlinx.coroutines.flow.StateFlow

interface IProjectRepository {
    val projects: StateFlow<List<ProjectSummary>>

    suspend fun refreshProjects(): ProjectCatalog
    suspend fun getProject(identifier: String): ProjectSummary
    suspend fun getBeadsRemoteStatus(identifier: String): BeadsRemoteStatus
    suspend fun provisionBeadsRemote(identifier: String, push: Boolean = true): BeadsRemoteProvisionResponse
    suspend fun createProject(
        name: String?,
        filesystemPath: String,
        gitUrl: String?,
    ): ProjectSummary

    suspend fun updateProject(
        identifier: String,
        filesystemPath: String?,
        gitUrl: String?,
    ): ProjectSummary

    suspend fun archiveProject(identifier: String): ProjectSummary
    suspend fun deleteProject(identifier: String)
    fun hasFreshProjects(maxAgeMs: Long): Boolean
    suspend fun refreshProjectsIfStale(maxAgeMs: Long): Boolean
}
