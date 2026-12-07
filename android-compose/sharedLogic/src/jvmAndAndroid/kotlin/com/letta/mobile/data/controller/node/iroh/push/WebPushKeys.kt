package com.letta.mobile.data.controller.node.iroh.push

import java.math.BigInteger
import java.util.Base64

internal fun decodePushKey(encoded: String, bytes: Int): ByteArray? {
    if (encoded.length > (bytes + 2) / 3 * 4) return null
    return try {
        Base64.getUrlDecoder().decode(encoded).takeIf { it.size == bytes }
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** SEC1 uncompressed secp256r1 point with finite, on-curve coordinates. */
internal fun decodePushPublicKey(encoded: String): ByteArray? {
    val point = decodePushKey(encoded, 65)?.takeIf { it[0] == 4.toByte() } ?: return null
    val x = BigInteger(1, point.copyOfRange(1, 33))
    val y = BigInteger(1, point.copyOfRange(33, 65))
    if (x >= P256_PRIME || y >= P256_PRIME) return null
    val rhs = (x.pow(3) - x * THREE + P256_B).mod(P256_PRIME)
    return point.takeIf { y.pow(2).mod(P256_PRIME) == rhs }
}

private val THREE = BigInteger.valueOf(3)
private val P256_PRIME = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
private val P256_B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
