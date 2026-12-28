package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.RuntimeProfileFiles
import ca.oculair.baken.data.node.core.runtime.smallJsonObject
import java.io.File
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject

internal class JoinedProfiles(val catalog: JsonObject, val handles: Map<String, String>) {
    fun matches(environment: Map<String, String>): Boolean {
        val current = environment[RuntimeModelProfiles.CATALOG_ENV]?.let { smallJsonObject(File(it)) }
        if (catalog != current) return false
        return currentHandles(environment) == handles
    }
}

internal fun readJoinedProfiles(path: Path): JoinedProfiles {
    require(path.fileName.toString() == RuntimeProfileFiles.CATALOG_FILE)
    val bindingsPath = path.resolveSibling(RuntimeProfileFiles.BINDINGS_FILE)
    val catalog = privateObject(path)
    val bindings = privateObject(bindingsPath)
    val sources = mapOf(RuntimeModelProfiles.CATALOG_ENV to path.toString(), RuntimeModelProfiles.BINDINGS_ENV to bindingsPath.toString())
    val handles = RuntimeModelProfiles.handles(sources) { if (it == path.toString()) catalog else bindings }.bareIds()
    require(catalog.isNotEmpty() && catalog.values.all { it is JsonObject })
    require(bindings.keys == catalog.keys && handles.keys == catalog.keys)
    return JoinedProfiles(catalog, handles)
}

private fun privateObject(path: Path): JsonObject {
    verifyJoinedInput(path)
    return requireNotNull(smallJsonObject(path.toFile()))
}

private fun currentHandles(environment: Map<String, String>) =
    RuntimeModelProfiles.handles(environment) { smallJsonObject(File(it)) }.bareIds()

private fun Map<String, String>.bareIds() = mapKeys { it.key.removePrefix("profile/") }
