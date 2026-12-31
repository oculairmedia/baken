package ca.oculair.baken.runtime.local.modelcatalog

import java.io.File
import java.security.MessageDigest

internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
}

internal fun cleanPartialModels(directory: File, names: Set<String>) {
    directory.listFiles()?.forEach { file ->
        val base = file.name.removeSuffix(".tmp")
        val partial = file.extension == "tmp" && base.substringAfterLast('.').toLongOrNull() != null
        if (partial && base.substringBeforeLast('.') in names) {
            file.delete()
        }
    }
}
