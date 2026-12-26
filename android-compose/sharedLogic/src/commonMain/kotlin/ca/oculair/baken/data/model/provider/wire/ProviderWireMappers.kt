package ca.oculair.baken.data.model.provider.wire

import ca.oculair.baken.data.model.CatalogRevision
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.ModelRouteId
import ca.oculair.baken.data.model.ProviderDefinitionId
import ca.oculair.baken.data.model.ProviderFieldId
import ca.oculair.baken.data.model.ProviderInstanceId
import ca.oculair.baken.data.model.ProviderRevision
import ca.oculair.baken.data.model.provider.CanonicalModelRoute
import ca.oculair.baken.data.model.provider.CredentialStatus
import ca.oculair.baken.data.model.provider.ModelAvailability
import ca.oculair.baken.data.model.provider.OperationalStatus
import ca.oculair.baken.data.model.provider.ProviderDefinition
import ca.oculair.baken.data.model.provider.ProviderFieldSchema
import ca.oculair.baken.data.model.provider.ProviderProtocol
import ca.oculair.baken.data.model.provider.RedactedProviderInstance
import ca.oculair.baken.data.model.provider.VisibilityPolicy
import kotlinx.collections.immutable.toPersistentList

/** Secret-safe typed wire failure. No payload-controlled text is included in diagnostics. */
internal open class ProviderWireContractException(
    val reason: Reason,
) : IllegalArgumentException(reason.diagnostic) {
    enum class Reason(val diagnostic: String) {
        MalformedPayload("Malformed provider-management payload"),
        UnsupportedVersion("Unsupported provider-management contract version"),
        HostMismatch("Provider payload host does not match active host"),
    }
}

internal class HostMismatchException : ProviderWireContractException(Reason.HostMismatch)

private fun requireSupportedContract(contractVersion: Int) {
    if (contractVersion != PROVIDER_MANAGEMENT_CONTRACT_VERSION) {
        throw ProviderWireContractException(ProviderWireContractException.Reason.UnsupportedVersion)
    }
}

private fun requireHost(expected: HostId, actual: String) {
    if (actual != expected.value) throw HostMismatchException()
}

internal fun ProviderFieldSchemaDto.toDomain(): ProviderFieldSchema = ProviderFieldSchema(
    id = ProviderFieldId(id),
    label = label,
    description = description,
    isSecret = isSecret,
    isRequired = isRequired,
    placeholder = placeholder,
)

internal fun ProviderFieldSchema.toDto(): ProviderFieldSchemaDto = ProviderFieldSchemaDto(
    id = id.value,
    label = label,
    description = description,
    isSecret = isSecret,
    isRequired = isRequired,
    placeholder = placeholder,
)

internal fun ProviderDefinitionDto.toDomain(): ProviderDefinition = ProviderDefinition(
    id = ProviderDefinitionId(id),
    displayName = displayName,
    description = description,
    supportedProtocols = supportedProtocols.map { raw ->
        ProviderProtocol.fromWire(raw).withoutUntrustedRaw()
    }.toPersistentList(),
    fields = fields.map { it.toDomain() }.toPersistentList(),
    defaultBaseUrl = defaultBaseUrl,
)

internal fun ProviderDefinition.toDto(): ProviderDefinitionDto = ProviderDefinitionDto(
    id = id.value,
    displayName = displayName,
    description = description,
    supportedProtocols = supportedProtocols.map { it.wireValue },
    fields = fields.map { it.toDto() },
    defaultBaseUrl = defaultBaseUrl,
)

internal fun RedactedProviderInstanceDto.toDomain(expectedHostId: HostId): RedactedProviderInstance {
    requireHost(expectedHostId, hostId)
    return toDomainAfterHostValidation(expectedHostId)
}

private fun RedactedProviderInstanceDto.toDomainAfterHostValidation(host: HostId): RedactedProviderInstance =
    RedactedProviderInstance(
        id = ProviderInstanceId(id),
        hostId = host,
        definitionId = ProviderDefinitionId(definitionId),
        displayName = displayName,
        baseUrl = baseUrl,
        credentialStatus = CredentialStatus.fromWire(credentialStatus).withoutUntrustedRaw(),
        operationalStatus = OperationalStatus.fromWire(operationalStatus).withoutUntrustedRaw(),
        revision = revision?.let(::ProviderRevision),
        configuredFieldIds = configuredFieldIds.map(::ProviderFieldId).toPersistentList(),
        configuredHeaderNames = configuredHeaderNames.toPersistentList(),
    )

internal fun ProviderInstancesListResponseDto.toDomain(expectedHostId: HostId): List<RedactedProviderInstance> {
    requireSupportedContract(contractVersion)
    requireHost(expectedHostId, hostId)
    instances.forEach { requireHost(expectedHostId, it.hostId) }
    return instances.map { it.toDomainAfterHostValidation(expectedHostId) }
}

internal fun ProviderInstanceResponseDto.toDomain(expectedHostId: HostId): RedactedProviderInstance {
    requireSupportedContract(contractVersion)
    requireHost(expectedHostId, instance.hostId)
    return instance.toDomainAfterHostValidation(expectedHostId)
}

internal fun RedactedProviderInstance.toDto(): RedactedProviderInstanceDto = RedactedProviderInstanceDto(
    id = id.value,
    hostId = hostId.value,
    definitionId = definitionId.value,
    displayName = displayName,
    baseUrl = baseUrl,
    credentialStatus = credentialStatus.wireValue,
    operationalStatus = operationalStatus.wireValue,
    revision = revision?.value,
    configuredFieldIds = configuredFieldIds.map { it.value },
    configuredHeaderNames = configuredHeaderNames.toList(),
)

internal fun ModelRouteDto.toDomain(expectedHostId: HostId): CanonicalModelRoute {
    requireHost(expectedHostId, hostId)
    return toDomainAfterHostValidation(expectedHostId)
}

private fun ModelRouteDto.toDomainAfterHostValidation(host: HostId): CanonicalModelRoute =
    CanonicalModelRoute(
        id = ModelRouteId(id),
        hostId = host,
        providerInstanceId = ProviderInstanceId(providerInstanceId),
        modelHandle = modelHandle,
        displayName = displayName,
        contextWindowLimit = contextWindowLimit,
        availability = ModelAvailability.fromWire(availability).withoutUntrustedRaw(),
        visibility = VisibilityPolicy.fromWire(visibility).withoutUntrustedRaw(),
        aliases = aliases.toPersistentList(),
        revision = revision?.let(::CatalogRevision),
    )

internal fun ModelRoutesListResponseDto.toDomain(expectedHostId: HostId): List<CanonicalModelRoute> {
    requireSupportedContract(contractVersion)
    requireHost(expectedHostId, hostId)
    routes.forEach { requireHost(expectedHostId, it.hostId) }
    return routes.map { it.toDomainAfterHostValidation(expectedHostId) }
}

internal fun CanonicalModelRoute.toDto(): ModelRouteDto = ModelRouteDto(
    id = id.value,
    hostId = hostId.value,
    providerInstanceId = providerInstanceId.value,
    modelHandle = modelHandle,
    displayName = displayName,
    contextWindowLimit = contextWindowLimit,
    availability = availability.wireValue,
    visibility = visibility.wireValue,
    aliases = aliases.toList(),
    revision = revision?.value,
)

private fun ProviderProtocol.withoutUntrustedRaw(): ProviderProtocol =
    if (this is ProviderProtocol.Unknown) ProviderProtocol.Unknown("unknown") else this

private fun CredentialStatus.withoutUntrustedRaw(): CredentialStatus =
    if (this is CredentialStatus.Unknown) CredentialStatus.Unknown("unknown") else this

private fun OperationalStatus.withoutUntrustedRaw(): OperationalStatus =
    if (this is OperationalStatus.Unknown) OperationalStatus.Unknown("unknown") else this

private fun ModelAvailability.withoutUntrustedRaw(): ModelAvailability =
    if (this is ModelAvailability.Unknown) ModelAvailability.Unknown("unknown") else this

private fun VisibilityPolicy.withoutUntrustedRaw(): VisibilityPolicy =
    if (this is VisibilityPolicy.Unknown) VisibilityPolicy.Unknown("unknown") else this
