package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.nucleusframework.energymanager.AwakeMode
import dev.nucleusframework.energymanager.EnergyManager

private object NucleusDesktopEnergyPolicy : DesktopEnergyPolicy {
    override fun acquireSystemAwake(): AutoCloseable = EnergyManager.acquireAwake(AwakeMode.SYSTEM_ONLY)

    override fun setLightEfficiency(enabled: Boolean) {
        if (enabled) EnergyManager.enableLightEfficiencyMode() else EnergyManager.disableLightEfficiencyMode()
    }
}

/** Holds an awake request while [working], independently of progress updates or the active agent name. */
@Composable
fun DesktopWorkEnergy(working: Boolean, policy: DesktopEnergyPolicy = NucleusDesktopEnergyPolicy) {
    DisposableEffect(working, policy) {
        policy.setLightEfficiency(enabled = !working)
        val lease = if (working) policy.acquireSystemAwake() else null
        onDispose {
            if (lease == null) policy.setLightEfficiency(enabled = false) else lease.close()
        }
    }
}
