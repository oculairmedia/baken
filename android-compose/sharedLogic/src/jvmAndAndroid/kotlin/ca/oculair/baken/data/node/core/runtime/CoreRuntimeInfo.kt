package ca.oculair.baken.data.node.core.runtime

import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.data.node.core.toRuntimeInfo
import ca.oculair.baken.data.node.info.RuntimePatchSetSource
import java.io.File
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a runtime host tells the core about its letta-code (runtime-host-v1 RH-9), read afresh on
 * every call so a restarted App Server's version and boot summary show at once: the version
 * [lettaCodeVersion] reports, the patch loader's boot summary from [patches] (its counts and its
 * `ids_sha256` digest), and the model handles [models] lists. The host never sees the patch ids
 * themselves, so the core takes the digest as the `lcp:` part of the parity string.
 */
class CoreRuntimeInfo(
    private val lettaCodeVersion: () -> String?,
    private val patches: RuntimePatchSetSource,
    private val models: () -> List<String>,
) {
    /** The core's view of the runtime now. */
    fun current(): RuntimeInfo =
        patches.current().toRuntimeInfo(lettaCodeVersion()?.takeIf(String::isNotBlank), models())

    companion object {
        /**
         * The `version` of the npm package whose `package.json` is [packageJson]: for letta-code,
         * `node_modules/@letta-ai/letta-code/package.json` beside the entry point the host launches.
         * Null when the file is missing, too large or has no string version.
         */
        fun packageVersion(packageJson: File): String? =
            (smallJsonObject(packageJson)?.get("version") as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf(String::isNotBlank)
    }
}
