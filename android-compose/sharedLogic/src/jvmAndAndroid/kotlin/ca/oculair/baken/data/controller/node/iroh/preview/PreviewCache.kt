package ca.oculair.baken.data.controller.node.iroh.preview

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

internal data class Preview(val width: Int, val height: Int, val jpeg: ByteArray)

internal expect fun renderPreview(bytes: ByteArray, edge: Int): Preview?

internal class PreviewCache(
    private val directory: File,
    private val budget: Long = 200L * 1024 * 1024,
    private val render: (ByteArray, Int) -> Preview? = ::renderPreview,
) {
    private val renders = java.util.concurrent.Semaphore(2)
    private val locks = mutableMapOf<String, Lock>()
    private class Lock(var users: Int = 0)

    fun get(bytes: ByteArray, edge: Int): Preview? {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val name = digest.joinToString("") { "%02x".format(it) }
        val file = File(directory, "$name-$edge-jpeg80-v1.preview")
        val lock = synchronized(locks) { locks.getOrPut(file.name) { Lock() }.also { it.users++ } }
        return try {
            synchronized(lock) { load(file, bytes, edge) }
        } finally {
            synchronized(locks) { if (--lock.users == 0) locks.remove(file.name) }
        }
    }

    private fun load(file: File, bytes: ByteArray, edge: Int): Preview? {
        val cached = runCatching { read(file) }.getOrNull()
        if (cached != null) return cached
        renders.acquire()
        val preview = try {
            render(bytes, edge)
        } finally {
            renders.release()
        } ?: return null
        runCatching { write(file, preview) }
        return preview
    }

    private fun read(file: File): Preview? {
        if (!file.isFile || file.length() !in 13L..16_777_216L) return null
        val result = DataInputStream(file.inputStream().buffered()).use {
            val width = it.readInt()
            val height = it.readInt()
            val size = it.readInt()
            require(size.toLong() == file.length() - 12)
            Preview(width, height, ByteArray(size).also(it::readFully))
        }
        file.setLastModified(System.currentTimeMillis())
        return result
    }

    @Synchronized
    private fun write(file: File, preview: Preview) {
        directory.mkdirs()
        val temp = File.createTempFile("jpeg", ".tmp", directory)
        try {
            DataOutputStream(temp.outputStream().buffered()).use {
                it.writeInt(preview.width)
                it.writeInt(preview.height)
                it.writeInt(preview.jpeg.size)
                it.write(preview.jpeg)
            }
            temp.renameTo(file)
        } finally {
            temp.delete()
        }
        val entries = directory.listFiles().orEmpty().filter { it.extension == "preview" }
        var used = entries.sumOf { it.length() }
        if (used <= budget) return
        for (entry in entries.sortedBy { it.lastModified() }) {
            val size = entry.length()
            if (entry.delete()) used -= size
            if (used <= budget) break
        }
    }
}
