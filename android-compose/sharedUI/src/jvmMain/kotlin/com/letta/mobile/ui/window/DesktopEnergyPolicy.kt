package com.letta.mobile.ui.window

/** Energy requests for one active interval of desktop agent work. */
interface DesktopEnergyPolicy {
    /** Acquires an independent system-only request, closed when the work interval ends. */
    fun acquireSystemAwake(): AutoCloseable

    /** Enables or disables the light idle efficiency setting. */
    fun setLightEfficiency(enabled: Boolean)
}
