package ca.oculair.baken.data.context.estimate

internal object TranscriptLineScanner {
    const val OVERSIZED_VALUE_MARKER_PREFIX = "\u0000OVERSIZED_VALUE:"
    private const val OVERSIZED_VALUE_MARKER_SUFFIX = "\u0000"

    fun scan(reader: java.io.Reader, maxInlineValueChars: Int, accept: (String, Long) -> Unit) {
        val scanner = LineScanner(maxInlineValueChars, accept)
        val buf = CharArray(16 * 1024)
        var count = reader.read(buf)
        while (count != -1) {
            repeat(count) { scanner.append(buf[it]) }
            count = reader.read(buf)
        }
        scanner.flush()
    }

    private class LineScanner(private val limit: Int, private val accept: (String, Long) -> Unit) {
        private val text = StringBuilder()
        private var inString = false
        private var escaped = false
        private var valueStart = -1
        private var valueLen = 0L
        private var collapsedLen = 0L
        private var lineCollapsed = 0L

        fun flush() {
            if (text.isNotBlank()) accept(text.toString(), lineCollapsed)
            text.setLength(0)
            inString = false
            escaped = false
            valueStart = -1
            valueLen = 0
            collapsedLen = 0
            lineCollapsed = 0
        }

        fun append(c: Char) {
            when {
                c == '\n' -> flush()
                c == '\r' -> Unit
                collapsedLen > 0 -> collapse(c)
                inString -> appendString(c)
                else -> appendOutsideString(c)
            }
        }

        private fun collapse(c: Char) {
            collapsedLen++
            if (!escaped && c == '"') {
                text.append(OVERSIZED_VALUE_MARKER_PREFIX).append(collapsedLen)
                    .append(OVERSIZED_VALUE_MARKER_SUFFIX).append('"')
                lineCollapsed += collapsedLen
                collapsedLen = 0
                inString = false
            } else {
                escaped = !escaped && c == '\\'
            }
        }

        private fun appendString(c: Char) {
            text.append(c)
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
                else -> {
                    valueLen++
                    if (valueLen > limit) {
                        text.setLength(valueStart)
                        collapsedLen = valueLen
                    }
                }
            }
        }

        private fun appendOutsideString(c: Char) {
            text.append(c)
            if (c == '"') {
                inString = true
                valueLen = 0
                valueStart = text.length
            }
        }
    }

}
