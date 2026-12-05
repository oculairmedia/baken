package com.letta.mobile.data.transport.identity

import kotlin.jvm.JvmInline

/** An opaque identity proven by the transport, before protocol-specific validation. */
@JvmInline
value class TransportPeerId(val value: String)
