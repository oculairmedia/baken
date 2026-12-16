package com.letta.mobile.data.chat.tools

import kotlinx.serialization.json.JsonObject

/**
 * The presenter of last resort, for any tool nothing else claims: "Called <name>" over its
 * preferred argument, opening to its arguments as `key: value` lines followed by its result. A file
 * the call names still opens in the preview.
 */
object GenericToolPresenter : ToolPresenter {
    override val id: String = "generic"

    override val matcher: ToolMatcher = ToolMatcher(listOf("*"))

    override fun line(call: ToolCallFacts, scope: ToolPresenterScope): ToolStepLine = ToolStepLine(
        verb = ToolVerb.Called,
        subject = codeModeTitle(call.name) ?: call.name,
        target = codeModeTarget(call) ?: ToolArguments.target(call),
        previews = listOfNotNull(ToolArguments.pathPreview(call)),
        failure = ToolArguments.exitFailure(call.result),
        presenterId = id,
    )

    override fun inset(call: ToolCallFacts, scope: ToolPresenterScope): ToolInset? = argumentsInset(call)

    /** [call]'s arguments as `key: value` lines (its raw text when not an object), then its result. */
    fun argumentsInset(call: ToolCallFacts): ToolInset? {
        if (codeModeTitle(call.name) != null) return codeModeInset(call)
        val fields = call.arguments?.let(ToolArguments::fields)
            ?: listOfNotNull(call.rawArguments.takeIf { it.isNotBlank() }?.let { ToolArgumentField(RAW_ARGUMENTS, it) })
        val result = call.result?.takeIf { it.isNotBlank() }
        if (fields.isEmpty() && result == null) return null
        return ToolInset.Arguments(fields, result)
    }

    /**
     * Code-mode tools return worktree metadata that used to be one large, opaque transcript. Keep
     * its useful facts in the row; retain scripts and the untouched response behind the normal
     * full-output disclosure for copy/link access.
     */
    private fun codeModeInset(call: ToolCallFacts): ToolInset? {
        val script = call.string(SCRIPT) ?: call.string("code")
        val argumentFacts = call.arguments?.let(ToolArguments::fields).orEmpty()
            .filterNot { it.key.lowercase() in setOf(SCRIPT, "code") }
        val resultFacts = resultFacts(call.result)
        val fields = (argumentFacts + resultFacts).distinctBy { it.key to it.value }
        val raw = call.result?.takeIf { it.isNotBlank() }
        val detail = listOfNotNull(
            script?.let { "Script:\n$it" },
            raw?.let { "Raw result:\n$it" },
        ).joinToString("\n\n").takeIf { it.isNotBlank() }
        if (fields.isEmpty() && detail == null) return null
        return ToolInset.Arguments(fields, detail)
    }

    /** Reads both JSON envelope responses and the labelled plain-text response emitted by CodeMode. */
    private fun resultFacts(raw: String?): List<ToolArgumentField> {
        val text = raw?.takeIf { it.isNotBlank() } ?: return emptyList()
        val objectResult = runCatching { ToolCallFacts("", text, null).arguments }.getOrNull()
        if (objectResult != null) return ToolArguments.fields(unwrapResult(objectResult))
            .filter { it.key.normalizedFactLabel() != null }
            .map(::codeModeFact)
        return text.lineSequence().mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) null else ToolArgumentField(line.take(separator).trim(), line.drop(separator + 1).trim())
        }.filter { (key, value) -> value.isNotBlank() && key.normalizedFactLabel() != null }.map(::codeModeFact).toList()
    }

    /** Common app-server envelopes put the useful worktree object under one of these keys. */
    private fun unwrapResult(value: JsonObject): JsonObject {
        val nested = RESULT_WRAPPERS.firstNotNullOfOrNull { key -> value[key] as? JsonObject }
        return nested ?: value
    }

    private fun codeModeFact(field: ToolArgumentField): ToolArgumentField =
        ToolArgumentField(field.key.normalizedFactLabel() ?: field.key, field.value)

    private fun String.normalizedFactLabel(): String? = when (lowercase().replace("_", "").replace("-", "").replace(" ", "")) {
        "path", "worktree", "worktreepath", "directory", "workingdirectory" -> "Path"
        "branch" -> "Branch"
        "base", "basecommit", "basesha", "baseref" -> "Base"
        "provisioning", "provision", "status" -> "Provisioning"
        else -> null
    }

    private fun codeModeTarget(call: ToolCallFacts): String? =
        codeModeTitle(call.name)?.let { CODE_MODE_TARGET_KEYS.firstNotNullOfOrNull(call::string).orEmpty() }

    private fun codeModeTitle(name: String): String? = when (name.lowercase()) {
        "codemode" -> "Code mode"
        "codemodewait" -> "Code mode wait"
        "enterworktree" -> "Enter worktree"
        else -> null
    }

    /** The key a call's arguments read under when they are not a JSON object. */
    const val RAW_ARGUMENTS: String = "arguments"

    private const val SCRIPT = "script"
    private val CODE_MODE_TARGET_KEYS = listOf("path", "worktree_path", "worktree", "working_directory")
    private val RESULT_WRAPPERS = listOf("result", "data", "worktree", "output")
}
