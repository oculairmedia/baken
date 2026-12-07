# push.config.get: Web Push configuration v1

A current, authenticated paired Iroh peer with `chat.read` can call this method. The serving connection supplies the caller's endpoint identity. The request carries no peer or owner ID.

- Params are an empty JSON object.
- A successful response contains `result: { "supported": true, "vapidPublicKey": "<base64url>" }`. The key is the
  host's public VAPID P-256 point in uncompressed SEC1 format, base64url encoded without padding.
- The handler returns `authz.denied` for an unauthenticated, unpaired, revoked, or insufficiently privileged caller.
  The transport can reject a missing capability with `forbidden` before dispatch.

Older hosts do not advertise `push_notifications_v1`. Clients keep their existing notification fallback and skip enrollment with those hosts. A direct call on an older host returns `Unknown method: push.config.get`.

The matching fixture is `push.config.get/config-v1.json`. It uses a fixed public test point.
