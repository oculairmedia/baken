package ca.oculair.baken.data.session

interface BackendScopedCache {
    suspend fun clearForBackendSwitch()
}
