package com.letta.mobile.data.canvas.workspace.local

import com.letta.mobile.data.canvas.CanvasAcl
import com.letta.mobile.data.canvas.CanvasCreateOptions
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.NotebookCanvasDocumentStore
import com.letta.mobile.data.canvas.NotebookLocalStore
import com.letta.mobile.data.canvas.workspace.DocumentWorkspaceProblem
import com.letta.mobile.data.model.CanvasId
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.automerge.ObjectId
import org.automerge.repo.Storage
import org.automerge.repo.StorageKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocalCanvasNotebookWorkspaceTest {
    @Test
    fun semanticRemapCannotRedirectAMountedDirtyNoteToAReplacementNotebook() = runBlocking {
        NotebookLocalStore(Files.createTempDirectory("canvas-note-remap-"), "remap-peer").use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val canvas = CanvasSession.create(canvases)
            val metadata = assertNotNull(canvases.get(canvas.canvasId))
            val storageId = notebooks.listDocuments().single()
            val workspace = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            assertTrue(workspace.open())
            val original = workspace.controller.state.value.current!!
            original.note.edit("keep on old identity")
            // Simulate a changed semantic mapping; this is test-only repository fixture mutation.
            notebooks.open(storageId)!!.withDocument { document ->
                document.startTransaction().use { tx ->
                    tx.set(ObjectId.ROOT, "canvasMetadata", Json.encodeToString(
                        CanvasDocument.serializer(), metadata.copy(id = CanvasId.generate()),
                    ))
                    tx.commit()
                }
            }.get()
            canvases.upsert(metadata)
            val replacement = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            assertTrue(replacement.open())
            val target = replacement.controller.state.value.current!!
            assertNotEquals(original.id, target.id)
            assertFalse(workspace.controller.open(target.id))
            assertSame(original, workspace.controller.state.value.current)
            assertEquals(DocumentWorkspaceProblem.SAVE_FAILED, workspace.controller.state.value.problem)
            assertEquals("keep on old identity", original.note.state.value.draft)
            assertEquals("", notebooks.read(storageId)?.markdown)
            assertEquals("", target.note.state.value.draft)
            assertTrue(replacement.controller.close())
        }
    }

    @Test
    fun existingForeignNotebookCannotReplaceTheCurrentEditor() = runBlocking {
        NotebookLocalStore(Files.createTempDirectory("canvas-note-foreign-"), "foreign-peer").use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val first = CanvasSession.create(canvases)
            val second = CanvasSession.create(canvases)
            val firstEntry = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(first.canvasId)
            val secondEntry = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(second.canvasId)
            assertTrue(firstEntry.open())
            assertTrue(secondEntry.open())
            val original = firstEntry.controller.state.value.current!!
            original.note.edit("retain on first canvas")
            val foreign = secondEntry.controller.state.value.current!!.id
            assertFalse(firstEntry.controller.open(foreign))
            assertEquals(DocumentWorkspaceProblem.DENIED, firstEntry.controller.state.value.problem)
            assertSame(original, firstEntry.controller.state.value.current)
            assertEquals("retain on first canvas", original.note.state.value.draft)
            assertTrue(firstEntry.controller.close())
            assertEquals("", secondEntry.controller.state.value.current!!.note.state.value.draft)
            assertTrue(secondEntry.controller.close())
        }
    }

    @Test
    fun revokedAuthorityAlsoRefusesDurabilityRetryWithoutReapplyingMarkdown() = runBlocking {
        val failing = AtomicBoolean(false)
        val wrap = { delegate: Storage ->
            object : Storage by delegate {
                override fun put(key: StorageKey, value: ByteArray): CompletableFuture<Void> =
                    if (failing.get()) CompletableFuture.failedFuture(IOException("injected storage failure"))
                    else delegate.put(key, value)
            }
        }
        NotebookLocalStore(Files.createTempDirectory("canvas-note-flush-"), "flush-peer", storage = wrap).use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val canvas = CanvasSession.create(canvases)
            val metadata = assertNotNull(canvases.get(canvas.canvasId))
            val storageId = notebooks.listDocuments().single()
            assertTrue(notebooks.persistCanvas(storageId))
            val workspace = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            assertTrue(workspace.open())
            val original = workspace.controller.state.value.current!!
            original.note.edit("accepted once")
            failing.set(true)
            assertFalse(original.note.save())
            assertTrue(original.note.state.value.pendingDurability)
            failing.set(false)
            canvases.upsert(metadata.copy(acl = CanvasAcl("foreign-owner")))
            assertFalse(original.note.retryPersistence())
            assertFalse(workspace.controller.close())
            assertSame(original, workspace.controller.state.value.current)
            assertEquals("accepted once", notebooks.read(storageId)?.markdown)
            canvases.upsert(metadata)
            assertTrue(original.note.retryPersistence())
            assertTrue(workspace.controller.close())
            assertEquals("accepted once", notebooks.read(storageId)?.markdown)
        }
    }

    @Test
    fun realCanvasMapsToExistingNotebookAndCloseIsDurableBeforeStoreShutdown() = runBlocking {
        val path = Files.createTempDirectory("canvas-note-entry-")
        NotebookLocalStore(path, "entry-peer").use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val canvas = CanvasSession.create(canvases, CanvasCreateOptions(title = "My existing canvas"))
            val storageId = notebooks.listDocuments().single()
            notebooks.insertMarkdown(storageId, 0, "# Existing local note")
            val original = assertNotNull(notebooks.read(storageId))
            val workspace = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            assertNull(workspace.controller.state.value.current)
            assertTrue(workspace.open())
            val note = workspace.controller.state.value.current!!.note
            assertEquals(original.id, note.id)
            assertNotEquals(canvas.canvasId.value, note.id.value)
            assertEquals("# Existing local note", note.state.value.draft)
            assertEquals(1, notebooks.listDocuments().size, "opening must not create a replacement or sample")
            note.edit("# Edited on Android\n😀 e\u0301")
            assertTrue(workspace.controller.close())
            NotebookLocalStore(path, "entry-durable-reader").use { reader ->
                assertEquals("# Edited on Android\n😀 e\u0301", reader.read(storageId)?.markdown)
                assertEquals(original.sceneJson, reader.read(storageId)?.sceneJson)
                assertEquals(canvas.canvasId, NotebookCanvasDocumentStore(reader).listAll().single().id)
            }
            assertTrue(workspace.open())
            assertEquals(note.id, workspace.controller.state.value.current?.id)
            assertEquals("# Edited on Android\n😀 e\u0301", workspace.controller.state.value.current?.note?.state?.value?.draft)
            assertTrue(workspace.controller.close())
        }
    }

    @Test
    fun missingAclPublicReadAndAgentNameCollisionNeverGrantHumanEditing() = runBlocking {
        NotebookLocalStore(Files.createTempDirectory("canvas-note-acl-"), "acl-peer").use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val canvas = CanvasSession.create(canvases)
            val original = assertNotNull(canvases.get(canvas.canvasId))
            val workspace = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            val forbidden = listOf(null, CanvasAcl("another-user"), CanvasAcl(
                ownerUserId = "another-user", writerAgentIds = setOf(CanvasSession.LOCAL_USER_ACTOR_ID),
            ))
            forbidden.forEach { acl ->
                canvases.upsert(original.copy(acl = acl))
                assertFalse(workspace.open())
                assertNull(workspace.controller.state.value.current)
                assertEquals(DocumentWorkspaceProblem.UNAVAILABLE, workspace.controller.state.value.problem)
            }
            canvases.upsert(original.copy(acl = CanvasAcl(
                ownerUserId = "another-user", writerUserIds = setOf(CanvasSession.LOCAL_USER_ACTOR_ID),
            )))
            assertTrue(workspace.open())
            assertTrue(workspace.controller.close())
            assertEquals(1, notebooks.listDocuments().size)
        }
    }

    @Test
    fun revokedAclRefusesSaveRefreshAndCloseWhileKeepingOriginalDraft() = runBlocking {
        NotebookLocalStore(Files.createTempDirectory("canvas-note-revoke-"), "revoke-peer").use { notebooks ->
            val canvases = NotebookCanvasDocumentStore(notebooks)
            val canvas = CanvasSession.create(canvases)
            val metadata = assertNotNull(canvases.get(canvas.canvasId))
            val storageId = notebooks.listDocuments().single()
            val workspace = localCanvasNotebookWorkspaceFactory(notebooks, canvases).create(canvas.canvasId)
            assertTrue(workspace.open())
            val original = workspace.controller.state.value.current!!
            original.note.edit("retained human draft")
            canvases.upsert(metadata.copy(acl = CanvasAcl("foreign-owner")))
            assertFalse(original.note.refresh())
            assertFalse(workspace.controller.close())
            assertSame(original, workspace.controller.state.value.current)
            assertEquals("retained human draft", original.note.state.value.draft)
            assertEquals("", notebooks.read(storageId)?.markdown)
            canvases.upsert(metadata)
            assertTrue(workspace.controller.close())
            assertEquals("retained human draft", notebooks.read(storageId)?.markdown)
        }
    }
}
