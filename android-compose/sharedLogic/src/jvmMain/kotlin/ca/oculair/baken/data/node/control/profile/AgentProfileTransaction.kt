package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** The caller holds the exclusive idle writer fence; the journal lives in the private managed root. */
internal class AgentProfileTransaction(
    root: Path,
    private val agent: AgentId,
    private val heldHere: () -> Boolean,
    private val busy: () -> Boolean,
) {
    private val backend = root.resolve("backend")
    private val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(agent.value.encodeToByteArray())
    private val journal = root.resolve("profile-undo-$encoded.json")

    fun switch(bindings: Map<String, String>, choices: Map<String, String> = emptyMap()): Unit {
        verify()
        val edits = if (Files.notExists(journal, NOFOLLOW_LINKS)) start(bindings, choices) else readJournal()
        require(edits.all { bindings[stringValue(it.assigned)] == stringValue(it.old) }) {
            "Profile bindings changed since migration began; restore before replanning"
        }
        val pending = edits.filter(::needsFinish)
        pending.forEach { edit -> replaceModel(path(edit), stringValue(edit.old), edit.assigned, ::verify) }
    }

    fun restore(): Unit {
        verify()
        if (Files.notExists(journal, NOFOLLOW_LINKS)) return
        readJournal().forEach { edit ->
            if (current(edit) == edit.assigned) replaceModel(path(edit), stringValue(edit.assigned), edit.old, ::verify)
        }
        verify()
        Files.delete(journal)
        if (AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(journal.parent)
    }

    private fun start(bindings: Map<String, String>, choices: Map<String, String>): List<ProfileEdit> {
        val edits = planAgentProfileEdits(backend, agent, encoded, bindings, choices)
        if (edits.isNotEmpty()) {
            verify()
            AtomicJsonFile.write(journal, Json.encodeToString(EDIT_LIST, edits), requireAtomic = true)
        }
        return edits
    }

    private fun needsFinish(edit: ProfileEdit): Boolean = when (current(edit)) {
        edit.old -> true
        edit.assigned -> false
        else -> error("An agent model changed since profile migration began; restore before replanning")
    }

    private fun current(edit: ProfileEdit): String? = runCatching {
        val file = path(edit)
        val record = readProfileObject(file) ?: return null
        if (edit.path.startsWith("conversations/") && conversationOwner(record) != agent.value) return null
        directOrProfileModel(record)?.let { modelToken(Files.readString(file)).value }
    }.getOrNull()

    private fun path(edit: ProfileEdit): Path {
        require(edit.path == "agents/$encoded.json" || CONVERSATION_PATH.matches(edit.path)) { "Invalid profile undo path" }
        val file = backend.resolve(edit.path)
        require(Files.isDirectory(backend, NOFOLLOW_LINKS) && Files.isDirectory(file.parent, NOFOLLOW_LINKS))
        if (edit.path.startsWith("conversations/")) require(Files.isDirectory(file.parent.parent, NOFOLLOW_LINKS))
        return file
    }

    private fun readJournal(): List<ProfileEdit> {
        require(Files.isRegularFile(journal, NOFOLLOW_LINKS)) { "Invalid profile undo file" }
        return Json.decodeFromString(EDIT_LIST, Files.readString(journal))
    }

    private fun verify() = verifyIdleHolding(heldHere, busy)
}

@Serializable
internal data class ProfileEdit(val path: String, val old: String, val assigned: String)

private val EDIT_LIST = ListSerializer(ProfileEdit.serializer())
private val CONVERSATION_PATH = Regex("conversations/[A-Za-z0-9_-]+/conversation\\.json")
