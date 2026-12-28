package ca.oculair.baken.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

private val DefaultEnergyPolicy: DesktopEnergyPolicy = NucleusDesktopEnergyPolicy()

/** Holds an awake request while [working], independently of progress updates or the active agent name. */
@Composable
fun DesktopWorkEnergy(working: Boolean, policy: DesktopEnergyPolicy = DefaultEnergyPolicy) {
    DisposableEffect(working, policy) {
        policy.setLightEfficiency(enabled = !working)
        val lease = if (working) policy.acquireSystemAwake() else null
        onDispose {
            if (lease == null) policy.setLightEfficiency(enabled = false) else lease.close()
        }
    }
}
