package com.letta.mobile.data.pairing

import com.letta.mobile.data.pairing.join.JoinRequestCodec

/** True when [raw] is a browser's sign-in code rather than a pairing invite ([JoinRequestCodec.isJoinCode]). */
fun isBrowserJoinCode(raw: String): Boolean = JoinRequestCodec.isJoinCode(raw)
