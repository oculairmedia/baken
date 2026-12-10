package com.letta.mobile.data.node.core

import kotlin.jvm.JvmInline

/** A core node's id: the node's public key as lowercase hex, as the core reports and accepts it. */
@JvmInline
value class CoreNodeId(val hex: String)
