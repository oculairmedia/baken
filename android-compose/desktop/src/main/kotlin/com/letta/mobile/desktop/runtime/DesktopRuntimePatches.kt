package com.letta.mobile.desktop.runtime

import com.letta.mobile.data.runtime.host.LettaCodeRuntimePatches
import java.io.File

/**
 * The lcp runtime patch loader and the profile-provider mod, shipped in [directory] beside the
 * bundled `letta-code-runtime` (the files of `scripts/appserver/runtime-patches`, the same ones a
 * Linux host loads; see [LettaCodeRuntimePatches]).
 */
internal data class DesktopRuntimePatches(val directory: File) {
    /** Imported through `NODE_OPTIONS`; registers the loader before letta.js loads. */
    val register: File get() = File(directory, LettaCodeRuntimePatches.REGISTER)

    /** The node-local mod that makes `profile/<id>` a model handle letta-code resolves. */
    val profileProvider: File get() = File(directory, "mods/${LettaCodeRuntimePatches.PROFILE_PROVIDER}")

    /** Whether every file the runtime needs is present. */
    fun isComplete(): Boolean =
        register.isFile && File(directory, LettaCodeRuntimePatches.LOADER).isFile && profileProvider.isFile

    companion object {
        /** The directory's name beside `letta-code-runtime` in the app resources. */
        const val DIRECTORY = "lcp-runtime-patches"

        /** The shipped patches beside the runtime whose node is [nodeExecutable], when complete. */
        fun besideRuntimeOf(nodeExecutable: File): DesktopRuntimePatches? =
            nodeExecutable.absoluteFile.parentFile?.parentFile
                ?.let { File(it, DIRECTORY) }
                ?.let(::DesktopRuntimePatches)
                ?.takeIf(DesktopRuntimePatches::isComplete)
    }
}
