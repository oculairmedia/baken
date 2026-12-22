package ca.oculair.baken.data.node.managed



import java.io.File

/** Installer-selected inputs, never an admission or writer capability. */
public class ManagedTrialHostLaunch(
    public val pair: File,
    public val reopen: Boolean,
    public val hostId: String,
    public val desktopId: String,
    public val library: File,
    public val child: File,
    public val entry: File,
)
