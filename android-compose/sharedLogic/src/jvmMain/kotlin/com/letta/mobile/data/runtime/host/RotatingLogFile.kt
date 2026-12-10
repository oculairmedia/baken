package com.letta.mobile.data.runtime.host

import java.io.File

/**
 * A log [file] that does not grow far past [maxBytes]: the line that finds it larger first moves it
 * aside to `<name>.previous`, replacing the one there, so one older generation is kept. Lines
 * appended from several threads of this process do not interleave.
 */
class RotatingLogFile(private val file: File, private val maxBytes: Long) {
    private val lock = Any()

    /** Appends [line] and a line break, rotating first when the file is past [maxBytes]. */
    fun append(line: String) {
        synchronized(lock) {
            file.parentFile?.mkdirs()
            if (file.length() > maxBytes) {
                val previous = File(file.parentFile, "${file.name}.previous")
                previous.delete()
                file.renameTo(previous)
            }
            file.appendText("$line\n")
        }
    }
}
