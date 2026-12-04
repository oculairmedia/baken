package com.letta.mobile.data.smoke

import com.letta.mobile.data.model.DisplayNames
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.NotebookCanvasDocumentStore
import com.letta.mobile.data.canvas.NotebookLocalStore
import com.letta.mobile.data.model.CanvasId
import java.util.UUID
import java.util.concurrent.FutureTask

/**
 * Probes of the native bindings on the paths a live session takes but a page walk does not: the
 * UniFFI callback structs a foreign future returns through (built when an Iroh path event fires on a
 * real connection), and an Automerge document created on an IO worker (what opening a conversation
 * that needs a new notebook does) and loaded back from disk (what every later launch does). Both run
 * where the app runs them, off the UI thread.
 *
 * Shared by every client: the desktop native smoke runs them in the GraalVM image, and the Android
 * release probe runs them in the R8-minified benchmark build, where a missing keep rule breaks the
 * same paths.
 */
object BindingProbes : NativeProbeSet {
    /** One callback result struct per UniFFI binding; each nests the binding's RustCallStatus by value. */
    private val CALLBACK_STRUCTS = listOf(
        "computer.iroh.UniffiForeignFutureResultVoid\$UniffiByValue",
        "com.letta.mobile.core.ffi.UniffiForeignFutureResultVoid\$UniffiByValue",
    )

    override fun probes(): Map<String, suspend () -> String> = mapOf(
        "uniffi-callback-structs" to suspend { withContext(Dispatchers.Default) { callbackStructs() } },
        "automerge-create" to suspend { automergeCreate() },
    )

    /** JNA lays a struct out (and instantiates its nested by-value structs) on construction. */
    private fun callbackStructs(): String {
        CALLBACK_STRUCTS.forEach { name ->
            val struct = Class.forName(name).getDeclaredConstructor().newInstance() as com.sun.jna.Structure
            check(struct.size() > 0) { "$name has no layout" }
        }
        return "${CALLBACK_STRUCTS.size} laid out"
    }

    /**
     * A throwaway notebook store on a temp directory, opened on a large-stack thread as the desktop
     * opens its own (DesktopNotebookCanvasStore), then a notebook created on an IO worker, where opening a
     * conversation that needs a new notebook creates it (NotebookCanvasDocumentStore runs it there).
     * A second store on the same directory then reads it back: loading a stored document hands the
     * native side a map of chunks to walk (Map.Entry over JNI), which creating one never does.
     */
    private suspend fun automergeCreate(): String {
        val directory = Files.createTempDirectory("letta-automerge-probe")
        try {
            val created = openStore(directory).use { notebooks ->
                val board = CanvasDocument(
                    id = CanvasId("probe-${UUID.randomUUID()}"),
                    conversationId = "probe",
                    title = "${DisplayNames.PRODUCT} native probe",
                )
                NotebookCanvasDocumentStore(notebooks).createForConversationIfAbsent(board)
            }
            val reloaded = openStore(directory).use { notebooks -> NotebookCanvasDocumentStore(notebooks).get(created.id) }
            check(reloaded?.title == created.title) { "${created.id} did not load back from disk" }
            return "created and reloaded ${created.id}"
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun openStore(directory: java.nio.file.Path): NotebookLocalStore {
        val open = FutureTask { NotebookLocalStore(directory, UUID.randomUUID().toString()) }
        Thread(null, open, "automerge-probe-open", LOAD_STACK_BYTES).apply { isDaemon = true }.start()
        return open.get(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private const val LOAD_STACK_BYTES = 32L shl 20
    private const val PROBE_TIMEOUT_SECONDS = 30L
}
