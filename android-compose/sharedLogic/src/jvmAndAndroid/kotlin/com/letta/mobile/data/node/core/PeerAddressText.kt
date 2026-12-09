package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.PeerAddress
import com.letta.mobile.core.ffi.peerAddressFromString
import com.letta.mobile.core.ffi.peerAddressToString

/**
 * This address as one line to copy, paste or put in a QR code (`baken-peer:v1:...`). The same
 * address always gives the same text; [parsePeerAddress] reads it back.
 */
fun PeerAddress.toShareText(): String = peerAddressToString(this)

/**
 * Reads the text [toShareText] writes; surrounding whitespace is ignored. Throws
 * `CoreException.InvalidArgument` when [text] is not a `baken-peer:v1:` address or holds a bad node
 * id or `ip:port`.
 */
fun parsePeerAddress(text: String): PeerAddress = peerAddressFromString(text)
