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

/**
 * The caller holds the exclusive idle writer fence; the journal lives in the private managed root.
 * If a record is switched again, restore uses its last direct handle before a switch.
 */
internal class AgentProfileTransaction(
    root: Path,
    private val agent: AgentId,
    private val heldHere: () -> Boolean,
    private val busy: () -> Boolean,
) {
    private val backend = root.resolve("backend")
    private val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(agent.value.encodeToByteArray())
    private val journal = root.resolve("profile-undo-$encoded.json")

    fun switch(bindings: Map<String, String>, choices: Map<String, String> = emptyMap()): Int {
        verify()
        val previous = if (Files.notExists(journal, NOFOLLOW_LINKS)) ProfileJournal(complete = true) else readJournal()
        val batch = if (previous.complete) start(previous, bindings, choices) else previous
        if (batch.complete) return 0
        if (batch.pending.any { bindings[stringValue(it.assigned)] != stringValue(it.old) }) {
            throw RestoreProfilesFirst("Profile bindings changed since migration began")
        }
        val pending = batch.pending.filter(::needsFinish)
        pending.forEach { edit -> replaceModel(path(edit), stringValue(edit.old), edit.assigned, ::verify) }
        writeJournal(ProfileJournal(complete = true, history = batch.restoreEdits()))
        return pending.size
    }

    fun restore(): Int {
        verify()
        if (Files.notExists(journal, NOFOLLOW_LINKS)) return 0
        var changed = 0
        val edits = readJournal().restoreEdits()
        val unreadable = edits.filter(::unreadable)
        if (unreadable.isNotEmpty()) throw ProfileUndoKept(unreadable.size)
        edits.forEach { edit ->
            if (current(edit) == edit.assigned) {
                replaceModel(path(edit), stringValue(edit.assigned), edit.old, ::verify)
                changed++
            }
        }
        verify()
        Files.delete(journal)
        if (AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(journal.parent)
        return changed
    }

    private fun start(previous: ProfileJournal, bindings: Map<String, String>, choices: Map<String, String>): ProfileJournal {
        val edits = planAgentProfileEdits(backend, agent, encoded, bindings, choices)
        val history = previous.history.filter { current(it) == it.assigned || unreadable(it) }
        val batch = ProfileJournal(complete = edits.isEmpty(), history = history, pending = edits)
        if (batch != previous) writeJournal(batch)
        return batch
    }

    private fun writeJournal(batch: ProfileJournal) {
        verify()
        AtomicJsonFile.write(journal, Json.encodeToString(ProfileJournal.serializer(), batch), requireAtomic = true)
    }

    private fun needsFinish(edit: ProfileEdit): Boolean = when (current(edit)) {
        edit.old -> true
        edit.assigned -> false
        else -> throw RestoreProfilesFirst("An agent model changed since profile migration began")
    }

    /** A record that is there but cannot be read now. One that was deleted, or whose model was changed, needs no undo. */
    private fun unreadable(edit: ProfileEdit): Boolean = runCatching {
        check(Files.isDirectory(backend, NOFOLLOW_LINKS))
        val file = backend.resolve(edit.path)
        !Files.notExists(file, NOFOLLOW_LINKS) && readProfileObject(file) == null
    }.getOrDefault(true)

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

    private fun readJournal(): ProfileJournal {
        require(Files.isRegularFile(journal, NOFOLLOW_LINKS)) { "Invalid profile undo file" }
        val contents = Files.readString(journal)
        if (contents.trimStart().startsWith('[')) {
            return ProfileJournal(complete = false, pending = Json.decodeFromString(EDIT_LIST, contents))
        }
        return Json.decodeFromString(ProfileJournal.serializer(), contents)
    }

    private fun verify() = verifyIdleHolding(heldHere, busy)
}

@Serializable
private data class ProfileJournal(
    val complete: Boolean,
    val history: List<ProfileEdit> = emptyList(),
    val pending: List<ProfileEdit> = emptyList(),
) {
    fun restoreEdits() = (history + pending).associateBy { it.path }.values.toList()
}

@Serializable
internal data class ProfileEdit(val path: String, val old: String, val assigned: String)

private val EDIT_LIST = ListSerializer(ProfileEdit.serializer())
private val CONVERSATION_PATH = Regex("conversations/[A-Za-z0-9_-]+/conversation\\.json")

internal class RestoreProfilesFirst(reason: String) : IllegalArgumentException(reason)

internal class ProfileUndoKept(val count: Int) : IllegalStateException()
