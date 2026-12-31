package ca.oculair.baken.cli.commands

import ca.oculair.baken.data.controller.node.IrohRelayConfig
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import java.net.URI

/** Host endpoint only; the optional core binds separately. */
internal fun CliktCommand.hostRelayUrls() = option(
    "--iroh-relay-url",
    envvar = "LETTA_IROH_RELAY_URL",
    help = "HTTPS relay origin replacing the public relay set (repeatable).",
).multiple()

/** Select the relay set before starting any host services. */
internal fun hostRelayConfig(urls: List<String>, directOnly: Boolean): IrohRelayConfig = when {
    urls.isEmpty() && directOnly -> IrohRelayConfig.Disabled
    urls.isEmpty() -> IrohRelayConfig.Default
    directOnly -> throw UsageError("--iroh-relay-url conflicts with --direct-only (--core-no-relays)")
    !urls.all(::validRelayOrigin) -> throw UsageError("--iroh-relay-url requires an HTTPS origin like https://relay.example:443")
    else -> IrohRelayConfig.Custom(urls)
}

private fun validRelayOrigin(value: String): Boolean {
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) && uri.hasValidAuthority() &&
        uri.rawPath in listOf("", "/") && uri.query == null && uri.fragment == null
}

private fun URI.hasValidAuthority(): Boolean = host != null && userInfo == null &&
    !rawAuthority.endsWith(":") && (port == -1 || port in 1..65535)
