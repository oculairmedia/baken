# Pairing invite creation v1

An authenticated administrator calls `pair.invite.create` to issue a single-use invitation.
The request can include a device `name`, `ttl_ms`, a `role` or explicit `capabilities`, an
`agent_ids` scope and a `qr` boolean. Existing pairing policy validates the requested grant.

The embedded desktop node can serve its local shell before the peer endpoint is listening.
While the endpoint is starting, or after binding fails, creation returns the error
`pairing_unavailable: node is not reachable yet`. This applies to plain and QR invitations.
The host stores no invite and never calls the QR signer. Existing invites can still be listed
and revoked. A later request can succeed once the peer endpoint is ready.

On success the result includes `invite`, `invite_id`, `deep_link`, `expires_at_ms`,
`suggested_name`, `capabilities` and `agent_ids`. When requested and available the signed
`qr_invite` and `pair_link` are also returned. Only `invite_id` identifies the invitation
publicly. Never log a token, link or QR envelope.

The refusal fixture exercises the full router without generating a live secret.
