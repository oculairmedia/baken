package ca.oculair.baken.ui.pairing

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequesterState
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun NearbyRequestSection(host: NearbyHost, requester: NearbyRequester) {
    val target = JoinNodeId.parse(host.peer.value) ?: return
    val state by requester.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(requester) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { requester.cancel() }
        }
    }
    when (val current = state) {
        is NearbyRequesterState.Requesting -> Text("Contacting host...")
        is NearbyRequesterState.WaitingForApproval -> Text("On a paired device, open Settings and check nearby requests.")
        is NearbyRequesterState.Comparing -> {
            Text("Compare this code on the approving device.")
            Text(current.code.digits, style = MaterialTheme.typography.headlineMedium)
            Button(onClick = { requester.confirmCode(current.code) }) { Text("The codes match") }
            TextButton(onClick = { scope.launch { requester.cancel() } }) { Text("Codes differ - cancel") }
        }
        is NearbyRequesterState.Admitted -> Text("Connected")
        else -> {
            if (current is NearbyRequesterState.Refused) Text("Request declined.")
            if (current is NearbyRequesterState.Failed) Text("Could not pair. Try again or use a pairing link.")
            Button(onClick = { scope.launch { requester.request(target, JoinAccess.CHAT) } }) { Text("Request chat access") }
        }
    }
}
