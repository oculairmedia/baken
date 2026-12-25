package ca.oculair.baken.data.context.estimate

/** One lock per transcript in use. Different files never wait for each other; an unused lock is dropped. */
internal class TranscriptLocks {
    private class Entry {
        var users = 0
    }

    private val entries = HashMap<String, Entry>()

    fun <T> withLock(path: String, block: () -> T): T {
        val entry = synchronized(entries) { entries.getOrPut(path) { Entry() }.also { it.users += 1 } }
        try {
            return synchronized(entry) { block() }
        } finally {
            synchronized(entries) {
                entry.users -= 1
                if (entry.users == 0) entries.remove(path)
            }
        }
    }
}
