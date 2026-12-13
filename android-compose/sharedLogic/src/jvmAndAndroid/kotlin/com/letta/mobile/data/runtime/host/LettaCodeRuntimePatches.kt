package com.letta.mobile.data.runtime.host

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The lcp runtime patches (`scripts/appserver/runtime-patches`) as the runtimes a node ships use them:
 * the loader that patches letta.js and reports its boot summary, and the profile-provider mod that
 * makes `profile/<id>` a model handle resolved through the node's own binding. A Linux host loads the
 * same files; node.info `runtime_patches` says where each runtime's summary is read.
 */
object LettaCodeRuntimePatches {
    /** Imported through `NODE_OPTIONS`; registers [LOADER] before letta.js loads. */
    const val REGISTER = "letta-code-patch-register.mjs"

    /** The module hook that applies the patch steps to letta.js. */
    const val LOADER = "letta-code-patch-loader.mjs"

    /** The node-local mod letta-code loads from its global mods directory. */
    const val PROFILE_PROVIDER = "profile-provider.mjs"

    /** The boot summary a build that applied the steps ahead of time ships beside letta.js. */
    const val STATUS_FILE = "lcp-patches.status"

    /** Node's options variable; the loader is imported through it. */
    const val NODE_OPTIONS_ENV = "NODE_OPTIONS"

    /** The letta.js the loader patches; any other letta-code bundle in the process is reported, not patched. */
    const val CLI_PATH_ENV = "LETTA_CLI_PATH_REAL"

    /** Where the loader writes its boot summary line for a node that reads it. */
    const val STATUS_FILE_ENV = "LETTA_PATCH_STATUS_FILE"

    /** letta-code's override of its global mods directory. */
    const val MODS_DIR_ENV = "LETTA_MODS_DIR"

    /** letta-code's older name for [MODS_DIR_ENV]. */
    const val EXTENSIONS_DIR_ENV = "LETTA_EXTENSIONS_DIR"

    /** letta-code's override of its config root (`.letta` in the home directory). */
    const val CONFIG_DIR_ENV = "LETTA_CONFIG_DIR"

    /** The directory a bundled runtime ships the patches in, beside its `letta-code-runtime`. */
    const val DIRECTORY = "lcp-runtime-patches"

    /**
     * The profile-provider mod in [DIRECTORY], and in a runtime tree whose letta.js was patched when
     * it was built (the Android `nodejs-project`, which ships [STATUS_FILE] beside letta.js).
     */
    const val PROFILE_PROVIDER_PATH = "mods/$PROFILE_PROVIDER"

    /** Whether [directory] holds every file a runtime loads: [REGISTER], [LOADER] and [PROFILE_PROVIDER_PATH]. */
    fun isComplete(directory: File): Boolean =
        listOf(REGISTER, LOADER, PROFILE_PROVIDER_PATH).all { name -> File(directory, name).isFile }

    /**
     * The [DIRECTORY] beside the runtime directory that holds [nodeExecutable] when it is complete
     * ([isComplete]); null when the runtime ships no patches or only some of the files.
     */
    fun shippedBeside(nodeExecutable: File): File? =
        nodeExecutable.absoluteFile.parentFile?.parentFile
            ?.let { root -> File(root, DIRECTORY) }
            ?.takeIf { directory -> isComplete(directory) }

    /**
     * [environment] for the runtime `[nodeExecutable] [lettaEntryPoint]` under the loader shipped
     * beside it ([shippedBeside], [loaderEnvironment]), its boot summary in [statusFile].
     * [environment] as it is when no patches ship.
     */
    fun launchEnvironment(
        nodeExecutable: File,
        lettaEntryPoint: File,
        environment: Map<String, String>,
        statusFile: File,
    ): Map<String, String> {
        val shipped = shippedBeside(nodeExecutable) ?: return environment
        return environment + loaderEnvironment(File(shipped, REGISTER), lettaEntryPoint, environment[NODE_OPTIONS_ENV], statusFile)
    }

    /**
     * Readies the next spawn of the runtime that holds [nodeExecutable]. An earlier boot summary at
     * [statusFile] is dropped, so a runtime that starts without the loader reports no patch set
     * rather than a stale one, and the profile-provider mod shipped beside it goes into letta-code's
     * global mods directory for [environment] and [home] ([installShippedProfileProvider]). What is
     * missing or fails goes to [log]; the runtime starts either way.
     */
    fun prepareLaunch(
        nodeExecutable: File,
        statusFile: File,
        environment: (String) -> String? = System::getenv,
        home: File = File(System.getProperty("user.home")),
        log: (String) -> Unit,
    ) {
        statusFile.delete()
        val shipped = shippedBeside(nodeExecutable)
        if (shipped == null) {
            log("runtime patches: none ship with this runtime; letta.js runs unpatched")
        } else {
            installShippedProfileProvider(File(shipped, PROFILE_PROVIDER_PATH), environment, home, log)
        }
    }

    /**
     * Puts the shipped profile-provider mod [source] into letta-code's global mods directory for
     * [environment] and [home] ([globalModsDirectory], [installProfileProvider]), so a
     * `profile/<id>` model resolves through the node's own binding. A runtime built without the mod,
     * or a copy that fails, is reported to [log] and left as it was.
     */
    fun installShippedProfileProvider(source: File, environment: (String) -> String?, home: File, log: (String) -> Unit) {
        val mods = globalModsDirectory(environment, home)
        if (!source.isFile) {
            log("runtime patches: profile-provider mod not packaged at $source; profile/<id> models will not resolve")
            return
        }
        try {
            installProfileProvider(source, mods)
        } catch (error: IOException) {
            log("runtime patches: profile-provider mod not installed in $mods: $error")
        }
    }

    /**
     * The environment that runs [lettaEntryPoint] under the loader whose register script is
     * [register]: [nodeOptions] with that script imported first (as a file URL, so a path with spaces
     * stays one option), the loader pinned to [lettaEntryPoint], and its boot summary written to
     * [statusFile]. Options that already import the register script are kept as they are.
     */
    fun loaderEnvironment(register: File, lettaEntryPoint: File, nodeOptions: String?, statusFile: File): Map<String, String> {
        val inherited = nodeOptions?.trim().orEmpty()
        val options = if (REGISTER in inherited) {
            inherited
        } else {
            listOf("--import=${register.absoluteFile.toPath().toUri()}", inherited)
                .filter(String::isNotEmpty)
                .joinToString(" ")
        }
        return mapOf(
            NODE_OPTIONS_ENV to options,
            CLI_PATH_ENV to lettaEntryPoint.absolutePath,
            STATUS_FILE_ENV to statusFile.absolutePath,
        )
    }

    /**
     * letta-code's global mods directory for a runtime started with [environment] and home [home]
     * (letta.js `resolveDefaultGlobalModsDirectory`): [MODS_DIR_ENV] (or the older
     * [EXTENSIONS_DIR_ENV]), else `mods` under the config root ([CONFIG_DIR_ENV], else `.letta` in
     * [home]), else the older `extensions` there when only that one exists.
     */
    fun globalModsDirectory(environment: (String) -> String?, home: File): File {
        fun firstSet(vararg names: String): File? =
            names.firstNotNullOfOrNull { name -> environment(name)?.trim()?.takeIf(String::isNotEmpty) }?.let(::File)
        val configRoot = firstSet(CONFIG_DIR_ENV) ?: File(home, ".letta")
        val mods = File(configRoot, "mods")
        val legacy = File(configRoot, "extensions")
        return firstSet(MODS_DIR_ENV, EXTENSIONS_DIR_ENV)
            ?: if (!mods.exists() && legacy.exists()) legacy else mods
    }

    /**
     * Puts the profile-provider mod [source] into [modsDirectory] as [PROFILE_PROVIDER], replacing an
     * older copy through a rename so letta-code never loads a half-written file. An identical copy is
     * left alone. Returns the installed file.
     */
    @Throws(IOException::class)
    fun installProfileProvider(source: File, modsDirectory: File): File {
        val target = File(modsDirectory, PROFILE_PROVIDER)
        val bytes = source.readBytes()
        if (target.isFile && target.readBytes().contentEquals(bytes)) return target
        Files.createDirectories(modsDirectory.toPath())
        val temp = File.createTempFile("$PROFILE_PROVIDER.", ".tmp", modsDirectory)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
        return target
    }
}
