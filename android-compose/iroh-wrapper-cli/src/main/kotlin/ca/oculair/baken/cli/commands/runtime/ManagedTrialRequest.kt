package ca.oculair.baken.cli.commands.runtime

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.HexFormat

internal enum class TrialOperation { PROVISION, REOPEN }

internal class ManagedTrialRequest(
    val operation: TrialOperation,
    val pair: Path,
    val hostId: String,
    val desktopId: String,
    val library: Path,
    val child: Path,
    val entry: Path,
)

internal fun readManagedTrialRequest(input: InputStream): ManagedTrialRequest {
    require(readTrialLine(input) == "runtime-host-v3-trial-v2")
    val operation = when (readTrialLine(input)) {
        "provision" -> TrialOperation.PROVISION
        "reopen" -> TrialOperation.REOPEN
        else -> throw IllegalArgumentException()
    }
    val pair = canonicalTrialPath(readTrialLine(input))
    require(Files.isDirectory(pair, NOFOLLOW_LINKS))
    require(Files.getPosixFilePermissions(pair) == PRIVATE_DIRECTORY)
    require(Files.getOwner(pair) == Files.getOwner(Path.of("/proc/self")))
    val hostId = readTrialId(input)
    val desktopId = readTrialId(input)
    require(hostId != desktopId)
    val library = readPinnedAsset(input)
    val child = readPinnedAsset(input)
    require(library != child && Files.isExecutable(child))
    val entry = readPinnedAsset(input)
    require(entry.fileName.toString() == "letta.js")
    return ManagedTrialRequest(operation, pair, hostId, desktopId, library, child, entry)
}

internal fun readTrialLine(input: InputStream): String = buildString {
    while (length < MAX_LINE) {
        val byte = input.read()
        if (byte == '\n'.code) return@buildString
        require(byte in 32..126)
        append(byte.toChar())
    }
    throw IllegalArgumentException()
}

private fun canonicalTrialPath(value: String): Path = Path.of(value).also { path ->
    require(path.isAbsolute && path.normalize() == path && path.toRealPath() == path)
}

private fun readTrialId(input: InputStream): String = readTrialLine(input).also { require(it.matches(HEX_ID)) }

private fun readPinnedAsset(input: InputStream): Path {
    val path = canonicalTrialPath(readTrialLine(input))
    val expected = readTrialId(input)
    require(Files.isRegularFile(path, NOFOLLOW_LINKS))
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path, NOFOLLOW_LINKS).use { stream ->
        val buffer = ByteArray(8192)
        while (true) {
            val size = stream.read(buffer)
            if (size < 0) break
            digest.update(buffer, 0, size)
        }
    }
    require(HexFormat.of().formatHex(digest.digest()) == expected)
    return path
}

private const val MAX_LINE = 4096
private val HEX_ID = Regex("[0-9a-f]{64}")
private val PRIVATE_DIRECTORY = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
)
