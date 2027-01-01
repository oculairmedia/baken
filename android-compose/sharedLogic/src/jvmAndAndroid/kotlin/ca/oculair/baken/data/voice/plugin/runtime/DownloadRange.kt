package ca.oculair.baken.data.voice.plugin.runtime

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Resume only the exact missing suffix of the pinned file. */
internal class DownloadRange(private val size: Long, private val offset: Long) {
    fun applyTo(connection: HttpURLConnection) {
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
    }

    fun accepts(connection: HttpURLConnection): Boolean = if (offset == 0L) connection.responseCode == 200
        else connection.responseCode == 206 && connection.getHeaderField("Content-Range") == "bytes $offset-${size - 1}/$size"
}

/** Never let the HTTP stack forward credentials to a signed storage URL. */
internal fun gatedStream(
    source: URL,
    token: String?,
    range: DownloadRange = DownloadRange(0, 0),
    connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): InputStream {
    require(!token.isNullOrBlank()) { "Requires Hugging Face access token" }
    return modelStream(source, token, range, connect)
}

private fun URL.canAuthorize(hop: Int) = hop == 0 && host == "huggingface.co" && port in listOf(-1, 443)

private fun HttpURLConnection.nextLocation(): String {
    val location = getHeaderField("Location")
    val redirect = responseCode in listOf(301, 302, 303, 307, 308)
    disconnect()
    check(redirect && location != null) { "Check model access and accepted terms" }
    return location
}

internal fun modelStream(
    source: URL,
    token: String?,
    range: DownloadRange,
    connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): InputStream {
    var url = source
    repeat(6) { hop ->
        require(url.protocol == "https" && url.userInfo == null)
        val connection = connect(url).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 15_000
            range.applyTo(this)
            if (token != null && source.canAuthorize(hop)) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }
        if (range.accepts(connection)) return connection.inputStream
        url = URL(url, connection.nextLocation())
    }
    error("Too many redirects")
}

