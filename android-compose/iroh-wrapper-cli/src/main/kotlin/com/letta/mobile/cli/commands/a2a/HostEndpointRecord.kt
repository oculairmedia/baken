package com.letta.mobile.cli.commands.a2a

/** The single record the wrapper writes on bind (letta-mobile-xmpqm). */
data class HostEndpointRecord(
    val hostKey: String,
    val nodeIdHex: String,
    val directAddrs: List<String>,
)
