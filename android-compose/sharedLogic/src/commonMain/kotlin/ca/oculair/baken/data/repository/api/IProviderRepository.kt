package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.Provider
import ca.oculair.baken.data.model.ProviderCheckParams
import ca.oculair.baken.data.model.ProviderCreateParams
import ca.oculair.baken.data.model.ProviderId
import ca.oculair.baken.data.model.ProviderUpdateParams
import kotlinx.coroutines.flow.StateFlow

interface IProviderRepository {
    val providers: StateFlow<List<Provider>>
    suspend fun refreshProviders(name: String? = null, providerType: String? = null)
    suspend fun getProvider(providerId: ProviderId): Provider
    suspend fun createProvider(params: ProviderCreateParams): Provider
    suspend fun updateProvider(providerId: ProviderId, params: ProviderUpdateParams): Provider
    suspend fun checkProvider(params: ProviderCheckParams)
    suspend fun checkExistingProvider(providerId: ProviderId)
    suspend fun deleteProvider(providerId: ProviderId)
}
