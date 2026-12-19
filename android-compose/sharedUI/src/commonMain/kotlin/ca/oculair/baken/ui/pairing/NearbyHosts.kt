package ca.oculair.baken.ui.pairing

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryState
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private const val SEARCH_MS = 5_000

@Composable
internal fun NearbyHostsSection(
    discovery: NearbyHostDiscovery,
    requesterFor: (NearbyHost) -> NearbyRequester? = { null },
    onSelection: (NearbyHost?) -> Unit = {},
) {
    var scanning by remember(discovery) { mutableStateOf(false) }
    var selected by remember(discovery) { mutableStateOf<NearbyHost?>(null) }
    var message by remember(discovery) { mutableStateOf(PairingStrings.NEARBY_BODY) }
    val state by discovery.state.collectAsState()
    LaunchedEffect(discovery, scanning) {
        if (!scanning) return@LaunchedEffect
        message = discovery.browseUntilComplete()
        scanning = false
    }
    Column(Modifier.testTag(PairingTags.NEARBY_SECTION)) {
        Text(PairingStrings.NEARBY_TITLE, style = LettaTextStyles.titleSemibold)
        Text(
            if (scanning) PairingStrings.NEARBY_EMPTY else message,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
        )
        if (selected != null) {
            val host = checkNotNull(selected)
            val requester = remember(discovery, host) { requesterFor(host) }
            if (requester != null) NearbyRequestSection(host, requester)
            TextButton(onClick = {
                selected = null
                onSelection(null)
                message = PairingStrings.NEARBY_BODY
            }) { Text("Clear selection") }
        } else if (scanning) {
            val hosts = (state as? NearbyHostDiscoveryState.Searching)?.hosts.orEmpty()
            NearbyChoices(hosts) { host ->
                selected = host
                onSelection(host)
                message = host?.let(PairingStrings::nearbySelected) ?: PairingStrings.NEARBY_BODY
                scanning = false
            }
        } else {
            TextButton(onClick = { scanning = true }, modifier = Modifier.testTag(PairingTags.NEARBY_SEARCH)) {
                Text(if (message == PairingStrings.NEARBY_BODY) PairingStrings.NEARBY_SEARCH else PairingStrings.NEARBY_SEARCH_AGAIN)
            }
        }
    }
}

private suspend fun NearbyHostDiscovery.browseUntilComplete(): String = try {
    var result = search(SEARCH_MS)
    var sawHost = false
    while (result is NearbyHostDiscoveryState.Searching) {
        sawHost = sawHost || result.hosts.isNotEmpty()
        result = next()
    }
    when (result) {
        NearbyHostDiscoveryState.Unavailable -> PairingStrings.NEARBY_UNAVAILABLE
        is NearbyHostDiscoveryState.Selected -> PairingStrings.nearbySelected(result.host)
        else -> if (sawHost) PairingStrings.NEARBY_FINISHED else PairingStrings.NEARBY_NO_HOSTS
    }
} finally {
    withContext(NonCancellable) { close() }
}

@Composable
private fun NearbyChoices(hosts: List<NearbyHost>, onChoice: (NearbyHost?) -> Unit) {
    hosts.forEach { host ->
        TextButton(onClick = { onChoice(host) }, modifier = Modifier.testTag(PairingTags.nearbyHost(host))) {
            Text(PairingStrings.nearbyHost(host))
        }
    }
    TextButton(onClick = { onChoice(null) }, modifier = Modifier.testTag(PairingTags.NEARBY_CANCEL)) {
        Text(PairingStrings.CANCEL)
    }
}
