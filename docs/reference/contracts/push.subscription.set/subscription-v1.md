# push.subscription.set: Web Push enrollment v1

A current, authenticated paired Iroh peer with `chat.read` can call this method. The serving connection supplies the caller's endpoint identity. The request carries no peer or owner ID.

- Params contain `endpointUrl` (HTTPS URL string), `p256dh` (unpadded base64url uncompressed P-256 public point),
  and `auth` (unpadded base64url encoding of 16 bytes). The optional `deviceLabel` is a string capped at
  128 characters by the host. Unknown properties are rejected.
- Success returns `result: null` after storing or replacing the current caller's registration. Validation happens
  before the write. The host rejects unsafe endpoint addresses unless its operator has explicitly allowed that LAN host.
- Errors include `invalid_request` for malformed fields or a forbidden URL, `authz.denied` for an invalid pairing or
  insufficient privilege, and `push.subscription.capacity` when the host cannot add another enrollment. The
  transport can reject a missing capability with `forbidden` before dispatch.

The paired JVM host also returns `push.subscription.unsupported_proxy` when it cannot use the validated HTTPS destination under its configured proxy. This applies to a repeated registration as well as the first one. The phone can restore fallback delivery and retry the endpoint when the host route changes.

Older hosts do not advertise `push_notifications_v1`. Clients keep their existing notification fallback and skip enrollment with those hosts. A direct call on an older host returns `Unknown method: push.subscription.set`.

The matching fixture is `push.subscription.set/subscription-v1.json`. It uses synthetic key material and a fake DNS answer.
