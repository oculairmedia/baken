package ca.oculair.baken.data.voice.plugin

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

private const val SOURCE = "https://raw.githubusercontent.com/neuphonic/neutts/dfd1c3c88297c190f69ca6b7f7b3431373a211fa"
private const val SNAPSHOT = "0d00c58515ae2063ef41a9781a64005a0bab6ed0"
internal val mini = SpeechManifest(
    id = "neutts-mini-1", version = SNAPSHOT, kind = Role.SPEAKING, displayName = "NeuTTS Mini 1",
    languages = listOf("en"), license = "NeuTTS Open License 1.1", credits = "Neuphonic Limited",
    capabilities = Claims(streaming = true, adjustableSpeed = false, presets = listOf("Arthur", "Nora")),
    files = listOf(
        Weight("neutts-backbone-q8_0.gguf", 54083840, "03385d49ed39ff33cb560cb996b4d687c2bd504d9f9cc4bc1e829ee6deb7c119"),
        Weight("neutts-decoder-q8_0.gguf", 24452704, "3d08dd4dc9ba827b15aa14dc6e3f84bf5fee78d72f4e70ceb204090025bdc72d"),
        Weight("arthur.mtv", 57572, "695b56bd17746bbe4a361a767b16325086f1c80012b412a7e71ca403f6152b65"),
        Weight("nora.mtv", 88424, "1e4c43d6a50ba9e9f0c074ce9383d772e352a80f75b6c2a681a1a3d8073fb361"),
        Weight("base.txt", 249, "9e653d0477290c36e0570901d3f6dbf35f369e06aa551dc23770bb700e154555"),
        Weight("english.txt", 447, "8e4a9a8337bda4ae2a708e32fba44eb5ac858e1200830604634dedad0e613251"),
    ),
)

internal fun miniDownload(weight: Weight, token: String?, offset: Long): InputStream {
    val name = weight.name
    val source = when {
        name.endsWith(".mtv") -> "$SOURCE/neutts/voices/$name"
        name.endsWith(".txt") -> "$SOURCE/runtime/src/runtime/text/resources/${name.substringBefore('.')}/acronyms.txt"
        else -> "https://huggingface.co/neuphonic/neutts-mini-1/resolve/$SNAPSHOT/$name"
    }
    return gatedStream(URL(source), token, DownloadRange(weight.size, offset))
}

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

internal fun miniDetails(): Map<String, String> {
    val source = "https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa"
    val info = "Neuphonic Limited 2025–2026. Commercial use below USD 1 million annual revenue. " +
        "Arthur: VCTK 0.92, University of Edinburgh, Yamagishi et al. (2019), p232_010_mic1. " +
        "Nora: Google FLEURS, Conneau et al. (2022), en_us 16941394748691877131. " +
        "Both CC BY 4.0, cleaned with NVIDIA RE-USE and encoded. Nora transcript: FLoRes, CC BY-SA 4.0."
    return mapOf(
        "credits" to info,
        "terms" to "https://huggingface.co/neuphonic/neutts-mini-1",
        "token" to "https://huggingface.co/settings/tokens",
        "license" to "$source/LICENSE",
        "sources" to "$source/neutts/voices/VOICES.md",
    )
}
