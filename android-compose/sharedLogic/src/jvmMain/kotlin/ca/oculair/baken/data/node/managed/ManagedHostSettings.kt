package ca.oculair.baken.data.node.managed

import java.io.File

/** Files and transport policy for one managed host launch. */
public data class ManagedHostSettings(
    val dir: File,
    val reopen: Boolean,
    val library: File,
    val child: File,
    val entry: File,
    val bind: ManagedHostBind? = null,
    val relay: Boolean = false,
)
