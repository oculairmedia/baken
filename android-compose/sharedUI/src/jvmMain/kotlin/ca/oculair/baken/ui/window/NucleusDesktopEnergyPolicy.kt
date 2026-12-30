package ca.oculair.baken.ui.window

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
