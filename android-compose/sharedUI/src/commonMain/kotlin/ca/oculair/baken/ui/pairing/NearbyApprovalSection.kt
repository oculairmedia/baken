package ca.oculair.baken.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.pairing.nearby.join.NearbyApproval
import ca.oculair.baken.data.pairing.nearby.join.NearbyApprovalState
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import kotlinx.coroutines.launch

/** Explicit review surface for nearby join requests; it does not poll or approve automatically. */
@Composable
internal fun NearbyApprovalSection(rpc: AdminRpcInvoker) {
    val scope = rememberCoroutineScope()
    val approval = remember(rpc) { NearbyApproval(rpc::invoke) }
    val state by approval.state.collectAsState()
    Column(
        modifier = Modifier.fillMaxWidth().testTag("nearby_approval_section"),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        Text("Nearby join requests", style = LettaTextStyles.titleSemibold)
        when (val current = state) {
            NearbyApprovalState.Idle -> TextButton(
                onClick = { scope.launch { approval.load() } },
                modifier = Modifier.testTag("nearby_approval_load"),
            ) { Text("Check requests") }
            NearbyApprovalState.Loading -> Text(
                "Checking nearby requests…",
                style = MaterialTheme.typography.bodySmall,
            )
            is NearbyApprovalState.Requests -> {
                if (current.requests.isEmpty()) {
                    Text("No nearby join requests.", style = MaterialTheme.typography.bodySmall)
                }
                current.requests.forEach { request ->
                    Text(
                        "${request.name} requests ${accessLabel(request.access.wire)} access.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(
                        onClick = { scope.launch { approval.claim(request.id) } },
                        modifier = Modifier.testTag("nearby_approval_claim_${request.id.value}"),
                    ) { Text("Review ${request.name}") }
                }
                TextButton(onClick = { scope.launch { approval.load() } }) { Text("Refresh") }
            }
            is NearbyApprovalState.Comparing -> Comparison(current, approval)
            is NearbyApprovalState.Confirmed -> result("${current.name} was approved.", approval)
            is NearbyApprovalState.Rejected -> result("${current.name} was rejected.", approval)
            is NearbyApprovalState.PickNotApplied ->
                result("This Baken needs an update to pick agents. Check Devices for ${current.name}.", approval)
            is NearbyApprovalState.Error -> {
                Text(current.message, style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = { scope.launch { approval.load() } },
                    modifier = Modifier.testTag("nearby_approval_retry"),
                ) { Text("Try again") }
            }
        }
    }
}

@Composable
private fun result(message: String, approval: NearbyApproval) {
    Text(message, style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = approval::dismiss) { Text("Done") }
}

private fun accessLabel(access: String): String = when (access) {
    "chat" -> "chat"
    "desktop" -> "desktop"
    else -> access
}

@Composable
private fun Comparison(current: NearbyApprovalState.Comparing, approval: NearbyApproval) {
    val scope = rememberCoroutineScope()
    val claim = current.claim
    Text(
        "${claim.name} requests ${accessLabel(claim.access.wire)} access.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "Compare this code with the joining device before approving:",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        claim.comparisonCode.digits,
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.testTag("nearby_approval_code"),
    )
    TextButton(
        onClick = { scope.launch { approval.approve() } },
        modifier = Modifier.testTag("nearby_approval_approve"),
    ) { Text("Codes match — approve") }
    TextButton(
        onClick = { scope.launch { approval.reject() } },
        modifier = Modifier.testTag("nearby_approval_reject"),
    ) { Text("Codes differ — reject") }
}
