package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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
        val edits = readJournal().restoreEdits()
        val blocked = edits.count(::unreadable)
        if (blocked != 0) throw ProfileUndoKept(blocked)
        val changed = restoreEdits(edits)
        verify()
        Files.delete(journal)
        if (AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(journal.parent)
        return changed
    }

    private fun restoreEdits(edits: List<ProfileEdit>): Int {
        var changed = 0
        var blocked = 0
        edits.forEach { edit ->
            verify()
            when (val record = snapshot(edit)) {
                is ProfileSnapshot.Model -> if (record.restore(path(edit), edit)) changed++
                ProfileSnapshot.Unreadable -> blocked++
                else -> Unit
            }
        }
        if (blocked != 0) throw ProfileUndoKept(blocked)
        return changed
    }

    private fun start(previous: ProfileJournal, bindings: Map<String, String>, choices: Map<String, String>): ProfileJournal {
        val edits = planAgentProfileEdits(backend, agent, encoded, bindings, choices)
        val history = previous.history.filter { edit ->
            when (val record = snapshot(edit)) {
                is ProfileSnapshot.Model -> sameModel(record.token.value, edit.assigned)
                else -> record == ProfileSnapshot.Unreadable
            }
        }
        val batch = ProfileJournal(complete = edits.isEmpty(), history = history, pending = edits)
        if (batch != previous) writeJournal(batch)
        return batch
    }

    private fun writeJournal(batch: ProfileJournal) {
        verify()
        AtomicJsonFile.write(journal, Json.encodeToString(ProfileJournal.serializer(), batch), requireAtomic = true)
    }

    private fun needsFinish(edit: ProfileEdit): Boolean {
        val model = current(edit)
        return when {
            model != null && sameModel(model, edit.old) -> true
            model != null && sameModel(model, edit.assigned) -> false
            else -> throw RestoreProfilesFirst("An agent model changed since profile migration began")
        }
    }

    private fun unreadable(edit: ProfileEdit) = snapshot(edit) == ProfileSnapshot.Unreadable

    private fun current(edit: ProfileEdit) = (snapshot(edit) as? ProfileSnapshot.Model)?.token?.value

    private fun snapshot(edit: ProfileEdit): ProfileSnapshot = try {
        val file = path(edit, allowMissing = true)
        require(Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile)
        val text = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readBytes() }.decodeToString(throwOnInvalidSequence = true)
        val record = Json.parseToJsonElement(text) as JsonObject
        val foreign = edit.path.startsWith("conversations/") && conversationOwner(record) != agent.value
        if (foreign || directOrProfileModel(record) == null) ProfileSnapshot.Changed
        else ProfileSnapshot.Model(text, modelToken(text))
    } catch (_: NoSuchFileException) {
        ProfileSnapshot.Deleted
    } catch (_: Exception) {
        ProfileSnapshot.Unreadable
    }

    private fun path(edit: ProfileEdit, allowMissing: Boolean = false): Path {
        require(edit.path == "agents/$encoded.json" || CONVERSATION_PATH.matches(edit.path)) { "Invalid profile undo path" }
        val file = backend.resolve(edit.path)
        require(Files.isDirectory(backend, NOFOLLOW_LINKS))
        if (edit.path.startsWith("conversations/")) requireProfileDirectory(file.parent.parent, allowMissing)
        requireProfileDirectory(file.parent, allowMissing)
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

/** Two JSON strings can spell one model differently, for example with an escaped slash. */
private fun sameModel(token: String, other: String): Boolean = stringValue(token) == stringValue(other)

private sealed interface ProfileSnapshot {
    data class Model(val text: String, val token: MatchResult) : ProfileSnapshot {
        fun restore(file: Path, edit: ProfileEdit): Boolean {
            if (!sameModel(token.value, edit.assigned)) return false
            AtomicJsonFile.write(file, text.replaceRange(token.range, edit.old), requireAtomic = true)
            return true
        }
    }
    data object Changed : ProfileSnapshot
    data object Deleted : ProfileSnapshot
    data object Unreadable : ProfileSnapshot
}

private fun requireProfileDirectory(path: Path, allowMissing: Boolean) {
    if (allowMissing && Files.notExists(path, NOFOLLOW_LINKS)) throw NoSuchFileException(path.toString())
    require(Files.isDirectory(path, NOFOLLOW_LINKS))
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
