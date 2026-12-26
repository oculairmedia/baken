package ca.oculair.baken.data.pairing.join

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * What a browser that wants to sign in shows as its QR: who it is ([browser], the NodeId its
 * persistent identity dials as), what it calls itself ([displayName], chosen by the browser and so
 * NOT trusted: the phone shows it as a hint only), a one-time [nonce], and when it was drawn.
 *
 * It carries no secret that grants anything: knowing it lets nobody act as the browser (that needs the
 * browser's private key) and admits nobody (that needs an approving phone). [nonce] is still redacted
 * from [toString] because it ties a pending approval to this QR.
 */
data class JoinRequest(
    val browser: JoinNodeId,
    val displayName: String,
    val nonce: JoinNonce,
    val createdAtSec: Long,
) {
    override fun toString(): String = "JoinRequest(browser=$browser, name=$displayName, <nonce redacted>, createdAtSec=$createdAtSec)"
}

/** Why a scanned value is not a usable join request. */
enum class JoinFormatError { NOT_A_JOIN_CODE, MALFORMED }

/** Outcome of [JoinRequestCodec.parse]. */
sealed interface ParsedJoin {
    /** A well-formed request; whether it is still fresh is [JoinPolicy.check]'s question. */
    data class Valid(val request: JoinRequest) : ParsedJoin

    data class Invalid(val error: JoinFormatError) : ParsedJoin
}

/**
 * The join QR's text: `baken://join?t=letta-join-v1.<node hex>.<nonce>.<created sec>.<name>`.
 *
 * Every field is URL-safe (hex, base64url, decimal), so the link needs no percent-encoding, and the
 * whole link is at most [MAX_LINK_CHARS] characters: a version 10 QR at error correction M.
 * Dot-separated fields instead of JSON keep the QR small and the parser free of a JSON instance.
 */
@OptIn(ExperimentalEncodingApi::class)
object JoinRequestCodec {
    const val PAYLOAD_PREFIX = "letta-join-v1."
    const val LINK_PREFIX = "baken://join?t="

    /** Longest display name kept, in UTF-8 bytes; longer names are cut on a character boundary. */
    const val MAX_NAME_BYTES = 48

    /** 15 + 14 + 64 + 1 + 22 + 1 + 10 + 1 + 64. */
    const val MAX_LINK_CHARS = 192

    private const val FIELD_COUNT = 4
    private const val MAX_SECONDS_DIGITS = 10
    private val name64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** The scannable link for [request]. */
    fun encode(request: JoinRequest): String = buildString {
        append(LINK_PREFIX).append(PAYLOAD_PREFIX)
        append(request.browser.hex).append('.')
        append(request.nonce.text).append('.')
        append(request.createdAtSec).append('.')
        append(name64.encode(JoinDisplayName.clean(request.displayName).encodeToByteArray()))
    }

    /**
     * True when [raw] is a browser's sign-in code (the link or the bare payload) rather than a pairing invite,
     * so a scanner or deep link can send it to the approve flow. Whether it is well formed is [parse]'s question.
     */
    fun isJoinCode(raw: String): Boolean = raw.trim().let {
        it.startsWith(LINK_PREFIX, ignoreCase = true) || it.startsWith(PAYLOAD_PREFIX)
    }

    /** Reads a scanned or opened value: the link, or the bare `letta-join-v1.` payload. */
    fun parse(raw: String): ParsedJoin {
        val payload = payloadOf(raw.trim()) ?: return ParsedJoin.Invalid(JoinFormatError.NOT_A_JOIN_CODE)
        val request = requestOf(payload.split('.'))
        return if (request == null) ParsedJoin.Invalid(JoinFormatError.MALFORMED) else ParsedJoin.Valid(request)
    }

    private fun payloadOf(value: String): String? {
        val body = if (value.startsWith(LINK_PREFIX, ignoreCase = true)) value.substring(LINK_PREFIX.length) else value
        return body.takeIf { it.startsWith(PAYLOAD_PREFIX) }?.substring(PAYLOAD_PREFIX.length)
    }

    private fun requestOf(fields: List<String>): JoinRequest? {
        if (fields.size != FIELD_COUNT) return null
        val browser = JoinNodeId.parse(fields[0])
        val nonce = JoinNonce.parse(fields[1])
        val created = fields[2].takeIf(::isSeconds)?.toLong()
        val name = nameOf(fields[3])
        if (browser == null || nonce == null) return null
        if (created == null || name == null) return null
        return JoinRequest(browser, name, nonce, created)
    }

    private fun isSeconds(field: String): Boolean = field.length in 1..MAX_SECONDS_DIGITS && field.all { it in '0'..'9' }

    private fun nameOf(field: String): String? {
        val bytes = runCatching { name64.decode(field) }.getOrNull() ?: return null
        if (bytes.size > MAX_NAME_BYTES) return null
        val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull() ?: return null
        return JoinDisplayName.clean(text)
    }
}

/**
 * The browser-chosen name, made safe to show on an approving phone: control and format characters
 * (which include the bidirectional overrides and zero-width characters a spoofed name would use) are
 * dropped, whitespace runs collapse, and the result is cut to [JoinRequestCodec.MAX_NAME_BYTES].
 */
internal object JoinDisplayName {
    const val FALLBACK = "Browser"

    fun clean(raw: String): String {
        val visible = raw.split(WHITESPACE).map { it.filter(::isShown) }.filter { it.isNotEmpty() }.joinToString(" ")
        return cut(visible).ifEmpty { FALLBACK }
    }

    private val WHITESPACE = Regex("\\s+")

    private fun isShown(c: Char): Boolean = !c.isISOControl() && c.category != CharCategory.FORMAT

    private fun cut(text: String): String {
        var end = text.length
        while (text.substring(0, end).encodeToByteArray().size > JoinRequestCodec.MAX_NAME_BYTES) end--
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end).trimEnd()
    }
}

/** Whether a request may still be approved, as judged by the device reading it. */
enum class JoinFreshness { FRESH, EXPIRED, FROM_THE_FUTURE }

/**
 * Lifetimes. The QR is redrawn with a new nonce every [QR_TTL_SEC]; a phone refuses a request older
 * than that (or dated well ahead of its own clock); the host keeps an approval pending for at most
 * [PENDING_TTL_SEC] after the phone asked, whatever the QR says, so a wrong browser clock cannot
 * stretch a join.
 */
internal object JoinPolicy {
    const val QR_TTL_SEC = 180L
    const val CLOCK_SKEW_SEC = 120L
    const val PENDING_TTL_SEC = 120L

    fun check(request: JoinRequest, nowSec: Long): JoinFreshness = when {
        request.createdAtSec > nowSec + CLOCK_SKEW_SEC -> JoinFreshness.FROM_THE_FUTURE
        nowSec - request.createdAtSec > QR_TTL_SEC + CLOCK_SKEW_SEC -> JoinFreshness.EXPIRED
        else -> JoinFreshness.FRESH
    }

    /** The browser's own view: its QR (and any code it shows) stops being valid at this second. */
    fun browserDeadlineSec(request: JoinRequest): Long = request.createdAtSec + QR_TTL_SEC + PENDING_TTL_SEC
}
