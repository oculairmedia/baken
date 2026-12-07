# Encrypted Web Push for paired Baken phones

Revised against [main at fc264ef4](https://github.com/oculairmedia/baken/tree/fc264ef46e59983776dbf068509423004313ec9f). The first delivery target is Android. Baken’s paired host sends directly to the distributor-issued HTTPS endpoint. It owns the VAPID key. The phone owns its message-decryption key. No project credentials, Google Services JSON file or Baken-operated relay are needed. The selected push service still carries and queues the encrypted message. [UnifiedPush Android connector](https://github.com/UnifiedPush/android-connector) · [Embedded FCM distributor](https://github.com/UnifiedPush/android-embedded_fcm_distributor)

| PR | Product behavior | Verification |
| --- | --- | --- |
| N.1 | Paired peers register an encrypted delivery address through authenticated admin RPC. The JVM host can send a bounded card. | Wire and encryption vectors, actual EC key checks, owner-bound storage, endpoint and DNS validation, ownership matrix |
| N.2 | A paired host fans settled replies and new approvals out to eligible phones. | Real journal close, per-peer scope, revoke and re-registration races, queue isolation, delivery dedupe |
| N.3 | Android uses its chosen distributor or the embedded one. Decrypted cards enter the existing notification pipelines. | Host identity and VAPID rotation, app restart, permission, muted/foreground suppression, live/push duplicate delivery, both Android flavors |
| N.4 | Automatic mode retires the persistent foreground service after the paired host acknowledges registration. | Full preference matrix, service/receiver/worker guards, process-owned approval collection, shared settings and merged manifests |

## N.1 — Wire contract, host credentials and routes

Add `push.config.get`, `push.subscription.set` and `push.subscription.delete` to the admin ownership matrix and advertise `push_notifications_v1` only on a composed push host. The subscription contains the HTTPS endpoint and RFC 8291 `p256dh` and `auth` values. Derive the owner from the authenticated, currently paired endpoint. Ignore user-supplied identity for ownership. Validate the 65-byte uncompressed P-256 point and 16-byte secret. Bound the table. Replace a peer’s previous record atomically and only delete the exact registration that expired.

Generate the host key once, persist atomically with owner-only access, and preserve it across concurrent opens and restarts. The endpoint URL, subscription secret, private key and notification content must stay out of diagnostics. Use `com.interaso:webpush:1.3.0` behind the sender port for RFC 8291 encryption and RFC 8292 signing. Use Baken’s JVM transport factory for the POST. Inspect actual HTTP status, preserve cancellation, distinguish accepted messages from expired subscriptions and transient failures, and apply per-peer timeouts. A successful POST means the push service accepted the message. [Sender library](https://github.com/interaso/webpush) · [RFC 8291](https://www.rfc-editor.org/rfc/rfc8291) · [RFC 8292](https://www.rfc-editor.org/rfc/rfc8292)

Validate addresses at registration and at send. Reject userinfo, redirects, IP literals and non-public DNS results by default. Permit private distributors only under an explicit host allowlist. Bind the actual socket connection to a validated destination while retaining the endpoint hostname for TLS and VAPID. A DNS check separate from a second resolution leaves a race. Respect OS trust and routing. When the configured proxy cannot enforce the validated destination, return a redacted unavailable-route outcome. Verify the exact Ktor implementation used by the checkout.

The versioned card identifies its kind, agent and conversation. Replies carry a canonical message ID, optional run ID and short preview. Approvals carry the request ID and optional tool name. Enforce a byte limit on the complete serialized card before encryption, including escaped text and multibyte characters. Omit unnecessary optional fields and reject an oversized required identifier. Keep the service payload under 2 KiB before Web Push overhead.

## N.2 — Authorized host fanout

Reuse `NodeComposition`, `FeedJournalStore`, the existing pending-approvals stream, pairing store and connection registry. Register a listener beside the feed pusher. Snapshot or extract the public assistant reply outside the journal’s critical path. A terminal turn with a visible reply produces one card. Exclude reasoning, tool output and user echoes. Use the same message identity as live notifications. Deduplicate newly parked approvals and use a bounded URL-safe topic per conversation. Reply TTL is 24 hours and approval TTL is one hour. Partition work by peer, bound queues and timeouts, and continue serving healthy peers when one distributor stalls. [RFC 8030](https://www.rfc-editor.org/rfc/rfc8030)

Check the live pairing record, agent scope and durable conversation authority at send time. On this baseline the default chat role includes conversation management. A reduced chat-read-only grant can be tied to a currently viewed conversation. A disconnect cannot expand that grant. Skip a phone currently viewing the same conversation. Cancel its pending deliveries on revocation and compare the subscription generation before pruning a 404 or 410. A disconnected phone with appropriate durable scope still receives notifications.

The existing remote paired server is the Iroh wrapper’s serve path. Desktop’s embedded `startLocal` composition is process-local and supplies no pairing service. Expose the same shared installation to eligible JVM hosts and verify the paired server end to end. This work does not require opening a new desktop listener.

## N.3 — Android registration and ingress

Pin `org.unifiedpush.android:connector:3.3.6` and `embedded-fcm-distributor:3.1.0`. Both Play and sideload include the embedded distributor. Prefer the user’s selected external distributor and respect system selection before trying the embedded one. An installed embedded component alone cannot establish usable Play Services or microG delivery. Mark the registration active only after the distributor supplies valid keys and the correct paired host acknowledges them. Keep the fallback available on unsupported hosts and registration failures. The connector’s published POM declares JVM Tink 1.24.0. Inspect the resolved Android runtime classpath with AndroidX Security and test duplicate classes in both flavors. [Connector POM](https://repo.maven.apache.org/maven2/org/unifiedpush/android/connector/3.3.6/connector-3.3.6.pom) · [Distributor POM](https://repo.maven.apache.org/maven2/org/unifiedpush/android/embedded-fcm-distributor/3.1.0/embedded-fcm-distributor-3.1.0.pom)

Bind the distributor instance, encryption keys and VAPID identity to the paired host. Fence stale callbacks across host removal, re-pairing and key rotation. Allow offline acknowledgements to retry. Switching the displayed backend or temporarily losing connectivity preserves other saved pairings. Process unregistration and explicit removal even while disconnected. Keep registration secrets out of Android backup and logs.

Require a decrypted message, a current host registration, a supported version and bounded fields. Reply delivery enters `NotificationDeliveryCoordinator`. Approvals enter the existing attention gate and publisher. Apply permissions, agent mutes, foreground focus and duplicate suppression before posting. Android can show the inline card without dialing Iroh. A notification tap uses the existing authenticated destination and host identity.

## N.4 — Phone background policy and shared settings

| Device setting | Acknowledged Web Push | Missing, unsupported or pending registration |
| --- | --- | --- |
| Automatic | Use Web Push and cancel the persistent service, recovery alarm and heartbeat work | Keep the existing fallback available |
| Always connected | Keep the service available | Keep the service available |
| Disabled | Disable registration, ingress and fallback work | Keep background delivery off |

Loss of notification permission turns off background delivery in every mode. Keep approval observation process-owned and idempotent. Recheck policy at the alarm, worker and sticky service entry points to handle queued work and process recreation. Reconcile again when the app resumes after a system permission change. Render the transport, distributor selection, mode and re-sync through the shared Settings components. Offer a direct battery exemption only in the sideload variant when its fallback needs it. Verify that Play and root omit the exemption permission and sideload declares it.

## Acceptance and delivery evidence

Run shared wire, sender, runtime and ownership tests on the JVM, shared multiplatform compilation and ABI checks, and the architecture and Detekt gates. Run the Android unit tests for root, Play and sideload along with merged-manifest and duplicate-class checks. Keep synthetic plaintext, credentials and endpoints in test fixtures. Use the existing native desktop packaging probe to check availability of the selected JCA algorithms.

For device acceptance, record the application and OS versions, distributor, permission state and whether the app was backgrounded, its process was reclaimed, or the user explicitly force-stopped it. On an authorized test phone, exercise Doze reply and approval delivery, tap routing, allow/deny, unpair and distributor switching. Count notification duplicates and report observed latency. High urgency is a delivery request to the distributor. A sub-two-second wakeup is a measurement goal. Android can keep a force-stopped package stopped until user action. Mark real-device results pending until observed. [Android stopped state](https://developer.android.com/about/versions/15/behavior-changes-all#stopped-state) · [FCM delivery priority](https://firebase.google.com/docs/cloud-messaging/android-message-priority)
