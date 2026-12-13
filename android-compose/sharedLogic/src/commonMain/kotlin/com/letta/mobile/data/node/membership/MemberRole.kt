package com.letta.mobile.data.node.membership

/** A member's state in the membership view the core evaluated. */
enum class MemberState {
    /** A member: admitted and neither revoked nor moved to a new key. */
    ACTIVE,

    /** Revoked for good: refused on every connect, and never a member again. */
    REVOKED,

    /** Moved to a new key; the old key is retired. */
    ROTATED,
}

/** The capabilities a new member is admitted with: the core's device presets. */
enum class MemberRole(val label: String, val description: String) {
    DESKTOP("Desktop", "Runs agents, keeps a replica and takes over when a node fails"),
    PHONE("Phone", "Keeps a replica and answers approvals; runs no agents"),
    ALWAYS_ON("Always-on server", "Runs agents and keeps a replica; no shell"),
    READ_ONLY("Read-only", "Reads the catalog; changes nothing"),
}
