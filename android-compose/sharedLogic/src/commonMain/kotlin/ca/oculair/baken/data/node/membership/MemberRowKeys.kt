package ca.oculair.baken.data.node.membership

/** Row keys, which tag the rows for tests. */
object MemberRowKeys {
    const val SECTION = "constellation-members"
    const val LOADING = "members-loading"
    const val NOT_ADMIN = "members-not-admin"
    const val STATUS = "members-status"
    const val MEMBER = "member-"
    const val REVOKE = "member-revoke-"

    /** A member's held-agents row: this prefix and the member's id. */
    const val HELD = "member-held-"

    /** One held agent's chip: this prefix, the member's id, a dash and the agent's id. */
    const val HELD_AGENT = "member-held-agent-"
    const val INVITE = "members-invite"
    const val INVITE_ADDRESS = "members-invite-address"
    const val INVITE_QR = "members-invite-qr"
    const val INVITE_NODE = "members-invite-node"
    const val INVITE_CONSTELLATION = "members-invite-constellation"
    const val JOINER = "members-joiner"
    const val NAME = "members-joiner-name"
    const val ROLE = "members-joiner-role"
    const val ADMIT = "members-admit"
}

/** The section's words. */
internal object MemberCopy {
    const val TITLE = "Devices"
    const val SUPPORTING = "The devices in this constellation, as this device's core sees them."
    const val LOADING = "Reading the constellation's members…"
    const val NOT_ADMIN = "Only an admin can invite, admit or revoke devices."
    const val THIS_DEVICE = " (this device)"
    const val INVITE = "Invite a device"
    const val INVITE_SUPPORTING = "Show this device's address for the new device to join"
    const val INVITE_ADDRESS = "This device's address"
    const val INVITE_ADDRESS_SUPPORTING = "Copy it to the new device, or scan the code below"
    const val INVITE_QR = "Code with this device's address"
    const val INVITE_FAILED = "Couldn't read this device's address. Try again."
    const val NODE_ID = "Node ID"
    const val CONSTELLATION_ID = "Constellation ID"
    const val JOINER = "New device's address or node ID"
    const val JOINER_PLACEHOLDER = "baken-peer:v1:…"
    const val JOINER_SUPPORTING = "Paste what the new device shows"
    const val JOINER_PROBLEM = "Not a device address or node ID"
    const val NAME = "Its name"
    const val NAME_PLACEHOLDER = "Optional"
    const val ROLE = "Role"
    const val ADMIT = "Admit"
    const val ADMIT_FAILED = "Couldn't admit the device. Check its address and try again."
    const val REVOKE_SUPPORTING = "Refused from its next connect; it can rejoin only with a new key"
    const val REVOKE_MESSAGE = "It is refused from its next connect and can never rejoin with this key. This can't be undone."
    const val REVOKE_CONFIRM = "Revoke"
    const val REVOKE_FAILED = "Couldn't revoke the device. Try again."
    const val ONLINE = "Online"
    const val SEEN_JUST_NOW = "Last seen just now"
    const val NOT_SEEN = "Not seen since this device started"
    const val SEPARATOR = " · "

    fun revoke(label: String) = "Revoke $label"
    fun revokeTitle(label: String) = "Revoke $label?"
    fun admitted(label: String) = "Admitted $label"
    fun revoked(label: String) = "Revoked $label"
    fun lastSeen(age: String) = "Last seen $age ago"
    fun holds(count: Int) = if (count == 1) "Holds 1 agent" else "Holds $count agents"
}
