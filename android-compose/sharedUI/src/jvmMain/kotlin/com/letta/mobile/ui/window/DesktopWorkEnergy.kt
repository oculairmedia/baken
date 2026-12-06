package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.nucleusframework.energymanager.AwakeMode
import dev.nucleusframework.energymanager.EnergyManager

/** Energy requests for one active interval of desktop agent work. */
interface DesktopEnergyPolicy {
    /** Acquires an independent system-only request, closed when the work interval ends. */
    fun acquireSystemAwake(): AutoCloseable

    /** Enables or disables the light idle efficiency setting. */
    fun setLightEfficiency(enabled: Boolean)
}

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
