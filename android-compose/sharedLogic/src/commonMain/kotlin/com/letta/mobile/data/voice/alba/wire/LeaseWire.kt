package com.letta.mobile.data.voice.alba.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The operations of `POST /hf/lease`. */
enum class LeaseOp(
    /** The name on the wire. */
    val wire: String,
) {
    /** Explicit choice of this device: it becomes the owner and fences the previous one. */
    SELECT("select"),

    /** A wake on this device; never changes the owner. */
    TURN("turn"),

    /** Heartbeat from the owner. */
    RENEW("renew"),

    /** Hands-free turned off on the owner. */
    RELEASE("release"),

    /** Who owns the lease, for a standby device. */
    STATE("state"),
}

/** Who owns the lease, from the asking device's point of view. */
enum class LeaseFocus {
    /** The asking device owns it. */
    YOU,

    /** Another device owns it. */
    OTHER,

    /** Nobody owns it. */
    NONE,

    /** The server sent a value this client does not know. */
    UNKNOWN,
}

/** Why a turn was refused. */
enum class LeaseDenial {
    /** Another device owns the lease, or this epoch is stale. */
    STANDBY,

    /** Nobody owns the lease; the user must pick a device. */
    NO_ACTIVE_DEVICE,

    /** The server sent a reason this client does not know. */
    UNKNOWN,
}

/** The body of `POST /hf/lease`. */
@Serializable
data class LeaseRequest(
    /** The operation's wire name; see [LeaseOp]. */
    val op: String,
    /** The asking device. */
    val device: AlbaDeviceId,
    /** The epoch the device believes it holds; absent before it holds one. */
    val epoch: LeaseEpoch? = null,
) {
    /** Builders. */
    companion object {
        /** A request for [op] by [device], carrying [epoch] when known. */
        fun of(op: LeaseOp, device: AlbaDeviceId, epoch: LeaseEpoch? = null): LeaseRequest = LeaseRequest(op.wire, device, epoch)
    }
}

/**
 * Every answer of `POST /hf/lease`: the members present depend on the operation, so all are
 * optional. A renew that is stale answers HTTP 409 with this same body.
 */
@Serializable
data class LeaseResponse(
    /** Whether a select or turn was granted. */
    val granted: Boolean? = null,
    /** The epoch; the caller's own, and only while it holds the lease. */
    val epoch: LeaseEpoch? = null,
    /** The server's TTL in seconds. */
    @SerialName("ttl_s") val ttlSeconds: Double? = null,
    /** Whether a select changed the owner. */
    val changed: Boolean? = null,
    /** Why a turn was refused; see [denial]. */
    val reason: String? = null,
    /** Whether the caller owns the lease now (or, for release, whether it was released). */
    val ok: Boolean? = null,
    /** `you`, `other`, or absent when nobody owns it; see [focus]. */
    val active: String? = null,
    /** Seconds left before the lease expires. */
    @SerialName("expires_in") val expiresInSeconds: Double? = null,
    /** Whether a release was stale and ignored. */
    val stale: Boolean? = null,
) {
    /** Who owns the lease. */
    val focus: LeaseFocus
        get() = when (active) {
            null -> LeaseFocus.NONE
            "you" -> LeaseFocus.YOU
            "other" -> LeaseFocus.OTHER
            else -> LeaseFocus.UNKNOWN
        }

    /** Why a turn was refused, or null when none was given. */
    val denial: LeaseDenial?
        get() = when (reason) {
            null -> null
            "standby" -> LeaseDenial.STANDBY
            "no_active_device" -> LeaseDenial.NO_ACTIVE_DEVICE
            else -> LeaseDenial.UNKNOWN
        }
}
