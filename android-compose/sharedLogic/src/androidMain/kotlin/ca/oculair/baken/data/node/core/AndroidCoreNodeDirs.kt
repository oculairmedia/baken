package ca.oculair.baken.data.node.core

import android.content.Context
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import java.io.File

/** Where a core node keeps its store on Android: under no-backup files, so it never leaves the device in a backup. */
object AndroidCoreNodeDirs {
    /** The core slice probe's own store. */
    fun slice(context: Context): File = File(context.noBackupFilesDir, "core-slice")

    /** The opted-in light node's store, apart from the probe's. */
    fun lightNode(context: Context): File = File(context.noBackupFilesDir, "core-node")

    /** The APK's patch summary, independent of the light node's store and any extracted runtime. */
    fun packagedPatches(context: Context): RuntimePatchStatusFileSource = phonePatchStatus(context.assets::open)
}
