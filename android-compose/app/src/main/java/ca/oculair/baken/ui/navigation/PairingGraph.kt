package ca.oculair.baken.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import ca.oculair.baken.ui.pairing.PairDeviceBinding
import ca.oculair.baken.ui.pairing.PairDevicePage
import ca.oculair.baken.ui.screens.pairing.AndroidPairingShell
import ca.oculair.baken.ui.screens.pairing.PairInviteViewModel
import ca.oculair.baken.ui.screens.pairing.PairingViewModel
import ca.oculair.baken.ui.screens.pairing.QrScanScreen

/**
 * letta-mobile-g2d2i / dpv7m.2 / dpv7m.5: scan-to-pair (joining device) and
 * "Pair a device" (inviter). Both talk to the HOST: the scanner confirms the
 * host, redeems the host-minted invite and lands in chat; the inviter asks the
 * host to mint. "Pair a device" is the shared [PairDevicePage]; Android adds
 * only the share sheet.
 */
internal fun NavGraphBuilder.pairingRoutes(navController: NavHostController) {
    composable<PairingScanRoute>(
        enterTransition = drillInEnter,
        exitTransition = drillInExit,
        popEnterTransition = drillInPopEnter,
        popExitTransition = drillInPopExit,
    ) {
        QrScanScreen(
            onPaired = {
                navController.popBackStack(ShellWorkspaceRoute, inclusive = false)
            },
            onNavigateBack = { navController.popBackStack() },
        )
    }

    composable<PairingInviteRoute>(
        enterTransition = drillInEnter,
        exitTransition = drillInExit,
        popEnterTransition = drillInPopEnter,
        popExitTransition = drillInPopExit,
    ) {
        val viewModel: PairInviteViewModel = hiltViewModel()
        val agents by hiltViewModel<PairingViewModel>().agents.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val links = remember(context, scope) { AndroidPairingShell.linkSharer(context, scope) }
        PairDevicePage(
            binding = PairDeviceBinding(viewModel.session, agents, System::currentTimeMillis, links::share),
            onNavigateBack = { navController.popBackStack() },
        )
    }
}

