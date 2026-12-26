package ca.oculair.baken.data.pairing.join

import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * The frames on a [JoinChannel]. Host to browser: [Welcome], then [Admitted] or [Refused]. Browser to
 * host: [Mismatch] when the person says the codes differ. Nothing in a frame identifies its sender: the
 * channel's proven [JoinChannel.remote] does.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("t")
internal sealed interface JoinFrame {
    /** The host echoes the QR's nonce (so a stale QR's welcome is ignored) and adds its own. */
    @Serializable
    @SerialName("welcome")
    data class Welcome(
        @SerialName("nonce") val nonce: String,
        @SerialName("host_nonce") val hostNonce: String,
    ) : JoinFrame {
        override fun toString(): String = "Welcome(<redacted>)"
    }

    /**
     * The host let the device in. A host that knows what it granted says so: [access] (the role's wire name) and the
     * [agentIds] it may use (absent: every agent its approver may use). Older hosts send neither; both are optional.
     */
    @Serializable
    @SerialName("admitted")
    data class Admitted(
        @SerialName("access") val access: String? = null,
        @SerialName("agent_ids") val agentIds: List<String>? = null,
    ) : JoinFrame

    @Serializable
    @SerialName("refused")
    data object Refused : JoinFrame

    @Serializable
    @SerialName("mismatch")
    data object Mismatch : JoinFrame

    companion object {
        fun encode(frame: JoinFrame): String = LettaJson.wire.encodeToString(serializer(), frame)

        /** The frame, or null for anything that is not one (unknown type, damaged JSON). */
        fun decode(text: String): JoinFrame? = runCatching { LettaJson.wire.decodeFromString(serializer(), text) }.getOrNull()
    }
}

/** What the approver lets a browser do. Never admin: a browser is a chat client. */
enum class JoinAccess(val wire: String) {
    /** Read and send chat, manage conversations. */
    CHAT("chat"),

    /** Chat plus memory, tools, skills, schedules and projects (the desktop role). */
    DESKTOP("desktop"),
    ;

    companion object {
        fun of(wire: String?): JoinAccess? = entries.firstOrNull { it.wire == wire }
    }
}

/** The host's admin_rpc methods for signing a browser in, and their parameter and result keys. */
object JoinAdminWire {
    /** {link} -> {pending_id, host_node_id, host_nonce, browser_node_id, name}. Dials the browser. */
    const val ADMIT = "pair.join.admit"

    /**
     * Stores a joining device's grant. A browser sign-in sends {pending_id, access}. A nearby join sends
     * {requestId, hostNonce, access?, agent_ids?} (the claim's camel-case keys from [NearbyJoinAdminWire]). Both return
     * {node_id, name, capabilities, agent_ids?}.
     */
    const val CONFIRM = "pair.join.confirm"

    /** {pending_id} -> {cancelled}. Tells the browser no. */
    const val CANCEL = "pair.join.cancel"

    val METHODS: Set<String> = setOf(ADMIT, CONFIRM, CANCEL)

    const val LINK = "link"
    const val PENDING_ID = "pending_id"
    const val HOST_NODE_ID = "host_node_id"
    const val HOST_NONCE = "host_nonce"
    const val BROWSER_NODE_ID = "browser_node_id"
    const val NAME = "name"
    const val ACCESS = "access"

    /** Optional on a nearby confirm: the agents the approver picked for the new device; echoed in the result. */
    const val AGENT_IDS = "agent_ids"
    const val NODE_ID = "node_id"
    const val CAPABILITIES = "capabilities"
    const val CANCELLED = "cancelled"

    /** The capability that lets a paired device sign other devices in; admin.full implies it. */
    const val APPROVE_CAPABILITY = "devices.approve"
}

/**
 * Why the host refused a join call. Each refusal's message starts with its [code], so the approving device
 * can tell them apart without parsing prose.
 */
internal enum class JoinRefusalCode(val code: String, val text: String) {
    NOT_A_JOIN_CODE("join.invalid", "That is not a browser sign-in code."),
    EXPIRED("join.expired", "That code has expired. Ask the browser for a new one."),
    CLOCK_WRONG("join.clock", "That code is dated in the future. Check the clocks on both devices."),
    REPLAYED("join.replayed", "That code was already used. Ask the browser for a new one."),
    BUSY("join.busy", "Too many sign-ins are waiting. Finish or cancel one first."),
    UNREACHABLE("join.unreachable", "The browser could not be reached. Keep its page open and try again."),
    NOT_FOUND("join.not_found", "This sign-in is no longer waiting."),
    REFUSED_BY_BROWSER("join.refused_by_browser", "The browser said the codes do not match."),
    NOT_ALLOWED("join.not_allowed", "This device may not sign other devices in."),
    ;

    /** The refusal's wire message: code, then readable text. */
    val message: String get() = "$code: $text"

    companion object {
        /** The refusal a host error [message] carries, or null for any other failure. */
        fun of(message: String?): JoinRefusalCode? = message?.let { text -> entries.firstOrNull { text.contains(it.code) } }
    }
}
