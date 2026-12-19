package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.BeadsRemoteProvisionResponse
import ca.oculair.baken.data.model.BeadsRemoteStatus
import ca.oculair.baken.data.model.ProjectCatalog
import ca.oculair.baken.data.model.ProjectSummary

/**
 * Remote HTTP project admin surface used by
 * [ca.oculair.baken.data.repository.CachedProjectRepository].
 * Platform modules supply Ktor/[ProjectApi] bindings; Iroh traffic goes through
 * [ProjectIrohSource].
 */
interface ProjectRemoteSource {
    suspend fun listProjects(): ProjectCatalog
    suspend fun getProject(identifier: String): ProjectSummary
    suspend fun getBeadsRemoteStatus(identifier: String): BeadsRemoteStatus
    suspend fun provisionBeadsRemote(identifier: String, push: Boolean): BeadsRemoteProvisionResponse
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
}

/**
 * Iroh admin_rpc project surface. Implemented by
 * [ca.oculair.baken.data.repository.IrohAdminRpcProjectSource].
 */
interface ProjectIrohSource {
    fun shouldUseIroh(): Boolean
    suspend fun refreshProjects(): ProjectCatalog
    suspend fun getProject(identifier: String): ProjectSummary
    suspend fun getBeadsRemoteStatus(identifier: String): BeadsRemoteStatus
    suspend fun provisionBeadsRemote(identifier: String, push: Boolean): BeadsRemoteProvisionResponse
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
}
