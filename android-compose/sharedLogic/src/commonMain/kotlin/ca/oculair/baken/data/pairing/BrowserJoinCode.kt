package ca.oculair.baken.data.pairing

import ca.oculair.baken.data.pairing.join.JoinRequestCodec

/** True when [raw] is a browser's sign-in code rather than a pairing invite ([JoinRequestCodec.isJoinCode]). */
internal fun isBrowserJoinCode(raw: String): Boolean = JoinRequestCodec.isJoinCode(raw)
