package ca.oculair.baken.data.plugin.host

import ca.oculair.baken.data.model.PluginId

/** Captured executor metadata shared across hosts; [provider] remains an opaque host-owned binding. */
internal class RuntimeProviderRegistration<T>(
    val provider: T,
    val id: PluginId,
    val runtimeKind: String,
    contractVersions: Set<Int>,
) {
    val contractVersions: Set<Int> = contractVersions.toSet()
}
