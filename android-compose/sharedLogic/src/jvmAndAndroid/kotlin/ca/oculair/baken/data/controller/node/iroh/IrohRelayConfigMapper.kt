package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import computer.iroh.IrohException
import computer.iroh.RelayMode

/**
 * Converts platform-independent [IrohRelayConfig] to iroh's JVM [RelayMode] API.
 *
 * Internal utility for wiring the relay configuration into the iroh endpoint.
 */
internal object IrohRelayConfigMapper {
    /**
     * Converts [IrohRelayConfig] to iroh's [RelayMode].
     *
     * @throws IrohException if the relay URLs are invalid (e.g., malformed URL)
     */
    @Throws(IrohException::class)
    fun toRelayMode(config: IrohRelayConfig): RelayMode {
        return when (config) {
            is IrohRelayConfig.Default -> RelayMode.defaultMode()
            is IrohRelayConfig.Custom -> RelayMode.customFromUrls(config.urls)
            is IrohRelayConfig.Disabled -> RelayMode.disabled()
        }
    }
}

/** Retry only a home-relay timeout, after the first socket has been released. */
internal suspend fun <T : Any> withRelayFallback(config: IrohRelayConfig, bind: suspend (IrohRelayConfig) -> T?): T {
    bind(config)?.let { return it }
    if (config is IrohRelayConfig.Custom) {
        Telemetry.event("IrohNode", "homeRelay.startup_timeout", "configured" attr "custom", "used" attr "n0")
        bind(IrohRelayConfig.Default)?.let { return it }
    }
    error("Timed out waiting for a home relay")
}
