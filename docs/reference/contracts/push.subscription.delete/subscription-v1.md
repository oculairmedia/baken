# push.subscription.delete: Web Push removal v1

A current, authenticated paired Iroh peer with `chat.read` can call this method. The serving connection supplies the caller's endpoint identity. The request carries no peer or owner ID.

- Params are an empty JSON object.
- Success returns `result: null`. The host deletes only the enrollment from the caller's current pairing. The result
  is the same if no enrollment exists or a previous pairing owned it.
- The handler returns `authz.denied` for an unauthenticated, unpaired, revoked, or insufficiently privileged caller.
  The transport can reject a missing capability with `forbidden` before dispatch.

Older hosts do not advertise `push_notifications_v1`. Clients keep their existing notification fallback and skip enrollment with those hosts. A direct call on an older host returns `Unknown method: push.subscription.delete`.

The matching fixture is `push.subscription.delete/subscription-v1.json`. It exercises calls with and without a stored enrollment.
