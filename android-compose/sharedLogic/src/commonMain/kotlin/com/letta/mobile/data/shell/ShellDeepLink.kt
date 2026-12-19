package com.letta.mobile.data.shell

import com.letta.mobile.data.pairing.PairLink
import com.letta.mobile.data.pairing.isBrowserJoinCode

/** What an opened link asks the shell to do. */
sealed interface ShellLink {
    /** Show [destination]. */
    data class Open(val destination: ShellDestination) : ShellLink

    /**
     * A scan-to-pair link (`baken://pair?…`). It carries
     * a one-time secret: hosts hand it over in memory and open their pairing surface; it is never
     * a route argument and never printed.
     */
    data class Pair(val link: String) : ShellLink {
        override fun toString(): String = "Pair(<redacted>)"
    }
}

/**
 * The one parser for `baken://` links, shared by every client.
 *
 * - `baken://pair?qr=…` -> [ShellLink.Pair]
 * - `baken://conversations` -> the chat page; `baken://conversation/<id>` -> that conversation
 * - `baken://agent/<id>` -> that agent's newest conversation; `baken://settings` -> Settings
 * - `baken://<canonical route>` (see [ShellRoute]), e.g. `baken://skills?section=tools`
 *
 * Anything else, including the opaque `baken:settings` form and the retired `meridian://` and `letta://` schemes
 * (dropped with the rename), is null.
 */
object ShellDeepLink {
    private const val SCHEME = "baken://"

    fun parse(raw: String): ShellLink? {
        val value = raw.trim()
        // A browser's sign-in code goes where pairing links go: the pairing surface tells them apart.
        if (PairLink.isPairLink(value) || isBrowserJoinCode(value)) return ShellLink.Pair(value)
        if (!value.startsWith(SCHEME, ignoreCase = true)) return null
        val rest = value.substring(SCHEME.length)
        val head = rest.substringBefore('?').substringBefore('#')
        val host = head.substringBefore('/').lowercase()
        val id = head.substringAfter('/', missingDelimiterValue = "").trim('/').takeIf(String::isNotBlank)
        val destination = when (host) {
            "conversations" -> ShellDestination.Chat()
            "conversation" -> id?.let { ShellDestination.Chat(conversationId = it) }
            "agent" -> id?.let { ShellDestination.Chat(agentId = it) }
            else -> if (id == null) ShellRoute.decode(rest) else null
        }
        return destination?.let(ShellLink::Open)
    }

    /** The `baken://` link that opens [destination]. */
    fun linkTo(destination: ShellDestination): String = SCHEME + ShellRoute.encode(destination)
}
