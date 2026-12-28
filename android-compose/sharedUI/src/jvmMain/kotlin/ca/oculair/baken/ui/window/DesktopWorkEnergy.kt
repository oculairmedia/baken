package ca.oculair.baken.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.energymanager.AwakeMode
import dev.nucleusframework.energymanager.EnergyManager

internal class NucleusDesktopEnergyPolicy(
    private val platform: Platform = Platform.Current,
    private val lightEfficiency: (Boolean) -> Unit = { on ->
        if (on) EnergyManager.enableLightEfficiencyMode() else EnergyManager.disableLightEfficiencyMode()
    },
) : DesktopEnergyPolicy {
    override fun acquireSystemAwake(): AutoCloseable = EnergyManager.acquireAwake(AwakeMode.SYSTEM_ONLY)

    /**
     * Not on Linux: there it raises the drawing thread's nice value, and an ordinary user may not lower it again, so the
     * first idle moment would leave the app behind every other program until it is restarted.
     */
    override fun setLightEfficiency(enabled: Boolean) {
        if (platform != Platform.Linux) lightEfficiency(enabled)
    }
}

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
