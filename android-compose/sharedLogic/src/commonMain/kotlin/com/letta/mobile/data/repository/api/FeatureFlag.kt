package com.letta.mobile.data.repository.api

/**
 * A preview switch the user flips in Settings: its persisted preference key and its value until
 * flipped. Read and written through [ISettingsRepository.getFeatureFlag] / [ISettingsRepository.setFeatureFlag],
 * so a new preview is one entry here rather than another getter/setter pair on every repository.
 *
 * [LIVE_PLUGIN_VIEWS] controls whether plugin elements may mount live views; [CORE_LIGHT_NODE]
 * whether this device runs the Rust core as a light node.
 * Keep obsolete preferences out of this active switch registry.
 */
enum class FeatureFlag(val preferenceKey: String, val defaultEnabled: Boolean) {
    /**
     * This device's "Live plugin views" switch, set on the Plugins page. Off by
     * default, so plugin elements draw their fallback cards until the owner turns it on.
     */
    LIVE_PLUGIN_VIEWS("plugins.live_views", defaultEnabled = false),

    /**
     * This device's "Core node" developer switch. Off by default; on, the app runs the Rust core
     * beside its Kotlin paths as a light node that holds membership and replicas and runs no agents.
     */
    CORE_LIGHT_NODE("core.light_node", defaultEnabled = false),
}
