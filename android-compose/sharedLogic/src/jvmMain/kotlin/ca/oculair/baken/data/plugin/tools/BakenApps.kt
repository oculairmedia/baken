package ca.oculair.baken.data.plugin.tools

import ca.oculair.baken.data.plugin.app.AppPackage

import ca.oculair.baken.data.controller.capability.Capability
import ca.oculair.baken.data.controller.extras.ExternalToolCaller
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.HostExternalTool
import ca.oculair.baken.data.model.PluginId
import ca.oculair.baken.data.plugin.host.PluginHostRuntime
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class BakenApps(private val host: PluginHostRuntime, private val trusted: Set<String>) : HostExternalTool {
    override val name = "baken_apps"
    override val capability = Capability.ImageHydration
    override val description = "List, install/update, remove or undo an app. Undo applies once to the last change only; no redo. " +
        "Send pages/index.html plus optional .js, .css and .json files under pages/, 2 MiB total."
    override val inputSchema = Json.parseToJsonElement(
        """{"type":"object","additionalProperties":false,"required":["action"],"properties":{
        "action":{"type":"string","enum":["list","install","remove","undo"]},"id":{"type":"string","pattern":"^[a-z0-9]{1,40}$"},
        "title":{"type":"string"},"icon":{"type":"string"},"files":{"type":"object","additionalProperties":{"type":"string"}},
        "permissions":{"type":"array","maxItems":0}}}""",
    ).jsonObject

    override suspend fun invoke(input: JsonObject, agent: String?) = ExternalToolResult.Error(UNVERIFIED)

    override suspend fun invoke(input: JsonObject, caller: ExternalToolCaller): ExternalToolResult {
        val agent = caller.agentId?.takeIf { caller.isVerified && it.isNotBlank() } ?: return ExternalToolResult.Error(UNVERIFIED)
        return try {
            host.transactionLock.withLock { ExternalToolResult.Success(execute(input, agent)) }
        } catch (error: IllegalArgumentException) {
            ExternalToolResult.Error(error.message ?: "invalid app")
        }
    }

    private suspend fun execute(input: JsonObject, agent: String): String {
        val action = text(input["action"], "action")
        if (action == "list") {
            require(input.size == 1) { "list takes only action" }
            return list()
        }
        val key = text(input["id"], "id")
        require(key.matches(Regex("[a-z0-9]{1,40}"))) { "id: expected 1-40 lowercase letters or digits" }
        val id = PluginId("app.$key")
        require(action == "install" || input.size == 2) { "$action takes only action and id" }
        when (action) {
            "install" -> host.apps.install(id, agent, parse(input), agent in trusted)
            "remove" -> host.apps.remove(id, agent)
            "undo" -> host.apps.rollback(id, agent, agent in trusted)
            else -> throw IllegalArgumentException("unknown action: $action")
        }
        return receipt(action, id)
    }

    private fun list(): String {
        val state = host.state.value
        return state.apps.entries.joinToString("\n") { (id, history) ->
            "${id.removePrefix("app.")} owner=${history.owner} ${state[PluginId(id)]?.version ?: "removed"}"
        }.ifEmpty { "No apps" }
    }

    private fun receipt(action: String, id: PluginId): String {
        val plugin = host.state.value[id]
        if (action == "undo") {
            val restored = plugin?.let { "back to ${it.version}" + if (it.consented) "" else " awaiting consent" } ?: "removed"
            return "${id.value}: $restored. Undo cannot be undone."
        }
        return "$action ${id.value}: " +
            (plugin?.let { "${it.version} ${if (it.consented) it.state else "awaiting consent"}" } ?: "removed")
    }

    private fun parse(input: JsonObject): AppPackage {
        val extra = input.keys - setOf("action", "id", "title", "icon", "files", "permissions")
        require(extra.isEmpty()) { "unknown fields: $extra" }
        require("permissions" !in input || input["permissions"] == JsonArray(emptyList())) { "only permissions: [] supported" }
        val files = requireNotNull(input["files"] as? JsonObject) { "files: expected path to text object" }
        return AppPackage(text(input["title"], "title"), text(input["icon"], "icon"), files.mapValues { text(it.value, it.key) })
    }

    private fun text(value: JsonElement?, field: String): String {
        require(value is JsonPrimitive && value.isString) { "$field: expected string" }
        return value.content
    }

    private companion object {
        const val UNVERIFIED = "verified caller required"
    }
}
