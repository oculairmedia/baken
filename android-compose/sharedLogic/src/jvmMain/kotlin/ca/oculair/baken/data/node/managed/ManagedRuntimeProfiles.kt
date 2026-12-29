package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.data.controller.node.iroh.servicecredentials.permitsJoinedGateway
import ca.oculair.baken.data.node.control.profile.isValidProfileId
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.RuntimeProfileFiles
import ca.oculair.baken.data.node.core.runtime.smallJsonObject
import ca.oculair.baken.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.serialization.json.JsonObject

internal fun stageManagedProfiles(
    root: File, executable: File, entry: File, onBindings: (Map<String, String>) -> Unit = {},
): Map<String, String> {
    val catalog = root.resolve(RuntimeProfileFiles.CATALOG_FILE)
    val bindings = root.resolve(RuntimeProfileFiles.BINDINGS_FILE)
    if (listOf(catalog, bindings).all { Files.notExists(it.toPath(), NOFOLLOW_LINKS) }) return emptyMap()
    val catalogRows = catalog.profileObject()
    val bindingRows = bindings.profileObject()
    val sources = mapOf(RuntimeModelProfiles.CATALOG_ENV to catalog.path, RuntimeModelProfiles.BINDINGS_ENV to bindings.path)
    val handles = RuntimeModelProfiles.handles(sources) { if (it == catalog.path) catalogRows else bindingRows }
    validateProfiles(catalogRows, bindingRows, handles)
    onBindings(handles.toMap())
    val patches = checkNotNull(LettaCodeRuntimePatches.shippedBeside(executable)) { "Managed profiles require bundled runtime patches" }
    val config = root.resolve("profile-config").absoluteFile
    val gateway = gatewayEnvironment(root.resolve("gateway"))
    LettaCodeRuntimePatches.installProfileProvider(patches.resolve(LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH), config.resolve("mods"))
    val environment = gateway + ("LETTA_CONFIG_DIR" to config.path) + RuntimeProfileFiles.write(
        config, handles.map { (profile, handle) -> ModelProfileBinding(profile, handle) }, catalogRows,
    )
    return LettaCodeRuntimePatches.launchEnvironment(executable, entry, environment, root.resolve("lcp-patches.status"))
}

private fun validateProfiles(catalog: JsonObject, bindings: JsonObject, handles: Map<String, String>) {
    for (id in catalog.keys + bindings.keys) {
        require(isValidProfileId(id)) { "Invalid managed profile identifier" }
        require(catalog[id] is JsonObject) { "Missing or invalid catalog entry for profile $id" }
        val handle = handles["profile/$id"]
        require(handle != null && PROVIDER_HANDLE.matches(handle)) { "Missing or invalid binding for profile $id" }
    }
    require(catalog.isNotEmpty()) { "Managed profile catalog is empty" }
}

private fun File.profileObject(): JsonObject {
    if (Files.notExists(toPath(), NOFOLLOW_LINKS)) return JsonObject(emptyMap())
    require(Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) { "Invalid managed profile file: $name" }
    return requireNotNull(smallJsonObject(this)) { "Invalid managed profile file: $name" }
}

private fun gatewayEnvironment(file: File): Map<String, String> {
    if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return emptyMap()
    require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Invalid managed gateway file" }
    val lines = file.readLines()
    require(lines.size == 2 && permitsJoinedGateway(lines[0]) && lines[1].isNotBlank() && '\u0000' !in lines[1]) {
        "Invalid managed gateway configuration"
    }
    return mapOf("OPENAI_BASE_URL" to lines[0], "OPENAI_API_KEY" to lines[1],
        "LMSTUDIO_BASE_URL" to lines[0], "LMSTUDIO_API_KEY" to lines[1])
}

private val PROVIDER_HANDLE = Regex("[^/\\s]+/[^\\s]+")
