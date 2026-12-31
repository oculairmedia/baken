package ca.oculair.baken.data.pairing.journey.provision

import java.io.File
import java.io.IOException
import java.util.UUID

/** Connection bootstrap only. The setup journal and provider checkpoint are siblings. */
class SetupFiles(
    /** Provider checkpoint path, beside the first-agent intent and receipt. */
    val provider: File,
)

/** Unreadable bootstrap data is not grounds for preventing a new first open. */
internal fun <T> File.readSetup(decode: (String) -> T): T? {
    if (!isFile) return null
    return try {
        decode(readText())
    } catch (_: IllegalArgumentException) {
        setAside()
    } catch (_: IOException) {
        setAside()
    }
}

private fun File.setAside(): Nothing? {
    renameTo(resolveSibling("$name.invalid-${UUID.randomUUID()}"))
    return null
}

internal fun File.setupProvider(): String? = readSetup { id ->
    require(PROVIDER_ID.matches(id))
    id
}

private val PROVIDER_ID = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
