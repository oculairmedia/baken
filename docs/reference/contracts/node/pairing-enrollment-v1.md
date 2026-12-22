# Pairing enrollment v1

Frozen internal handshake between accepted pairing, membership and routing. Fixture:
`pairing-enrollment-v1.json`. This is not a new RPC or a change to pair links, transport
permissions, `node.agent.move`, or [runtime-host-v2](runtime-host-v2.md). Do not advertise
v1 until both native endpoints implement it. Absent or unknown versions keep old pairing.

## PE-1. Consent and identity

Only the designated owner creates genesis. The inviter must be an unrestricted, authenticated
owner admin at issue and use. Record the separately chosen **member** role and show it and its
capabilities at invite consent (Desktop, Phone without execution, Always-on server, Read-only;
existing core presets). Never derive it from a transport role or grant transport permissions.
No second join ceremony inside that approval. Existing pairs require explicit role approval
and the same proof. No browser, scoped pairing (even an empty non-null agent scope), missing
consent, discovery record or transport file can authorize membership.

On one successful redemption, durably associate the owner's approval with the selected,
carrier-authenticated joiner endpoint and the existing constellation. Persist this pending
receipt before acknowledging pairing, not a bearer token. An early enrollment notification
without the receipt cannot authorize a join. On each attempt require live participation,
a current unrestricted paired session, v1 and a native joiner. Check the joiner's
[node.info binding](../node.info/info-v1.md) against the actual session endpoint, never a
response field. Pin the proven core key before first signing. Endpoint, distinct core key
and genesis are each 32 bytes of lowercase hex. The immutable admission key is
`(genesis, endpoint, core, role)`; no mutable device name, address or agent list.

## PE-2. Ensure membership, then route

1. Serialize per durable device slot, including across restart. Look up that slot **without**
   filtering by the proposed admission key. Mismatched pins, restored/lost keys, conflicting
   genesis or role changes block enrollment before signing. Never replace, regenerate, merge,
   re-grant or start standalone as a fallback. Require explicit owner recovery / re-pair.
2. Ensure once for that key at the owner. Refresh authorization before signing. Sign an add
   over current heads only if absent, using the existing admin signer and its clock. Keep
   the durable receipt tied to that add; on a lost answer reconcile, never sign a duplicate.
   An unrelated pre-existing admission is not a receipt. A missing signer or incomplete
   exchange leaves the receipt pending. A resume uses the saved cursor, not a new invite.
3. Exchange signed membership envelopes, not a trusted active bit. Verify the entire chain
   against pinned genesis and local key via the native membership evaluator and bootstrap;
   reject any ignored envelope, wrong key, stale/incomplete heads or changed capabilities.
   Reconcile newer live revocations before serving. The port returns only a **verified**
   current result `(key, cursor, state)` or pending. Cursor is an opaque 32-byte lowercase
   hex checkpoint for the selected membership delta, not a sequence number to order locally.
4. Compare and commit the verified result against the previous slot and current authorization
   and heads. Refuse stale completions. Only after durable commit install the approved route
   to the proven peer, rechecking live authority at use. Repeating an identical completion
   must revalidate and repair a missing route without another add or duplicate route.
   Revoked and rotated keys are terminal tombstones. Withdraw routes on revocation, loss of
   authority, disconnect or opt-out independently of callbacks. A cached receipt alone never
   permits service. Retain verified state on disable. Cancellation and failures fail closed.

## PE-3. Budget and outcomes

Per selected pair per attempt: at most one binding and one ensure request with one optional
cursor, no roster, catalog, profiles or binding enumeration. One response page is limited to
64 envelopes and 256 KiB total signed bytes; enforce before buffering. An incomplete page
can advance a private staging cursor but cannot activate. Resume separately with capped,
jittered backoff, cancelled on stop/revoke; no in-handshake retry or background sweep.

The fixture varies one authenticated observation at a time from `accepted`. `proof` names a
case in `node.info/core-binding-vectors-v1.json`. `ACTIVE` means eligible for the selected
route only, never placement or execution authority. `DISABLED`, `UNSUPPORTED`, `RESTRICTED`,
`CONSENT_REQUIRED` leave transport alone. `INVALID_PROOF` needs a fresh binding, `CONFLICT`
requires review, `PENDING` needs a current verified answer, `RETIRED` requires owner recovery.
`requests` counts ensure calls, including those returning pending. No secrets on this boundary.

## PE-4. Isolated native Desktop binding

The matched scratch launcher alone owns a private, exclusive two-device slot. It holds
the designated owner key and genesis across attempts. It must not load an unrelated log,
replace an existing slot or issue a second invitation on resume. No new RPC or advertised
capability. Native endpoints in this binding are local to the launcher; use the authenticated
Iroh connection identity even in the isolated trial. Require an affirmative decision showing
both the Desktop preset (including execution, storage and takeover) and the separate unrestricted
transport admin grant. A refusal creates no invite. A pre-existing pair does not consume it
or acquire that approval.

The owner records the approved invite ID (never its bearer), genesis and Desktop role, then
records the winning endpoint and pairing time before reporting redemption. Pin the proven
core ID before signing. The slot holds at most one genesis, one direct Desktop add and one
terminal revoke. Require the native view to confirm the pinned admin, exact Desktop preset,
sole expected head and accepted envelopes. The add ID is the cursor. The launcher publishes
the existing managed bootstrap format only after verification and checks the same receipt
and live authorization at route use. Closing a session withdraws its route, not consent.
Revocation invalidates the route even if a signer is absent. Never use a stale bootstrap file
as permission to connect. This bounded local binding is not a network enrollment protocol.

### PE-4a. Packaged local first enrollment (explicit opt-in)

Only a matched installer may bootstrap a new private pair. Before either
side creates state the parent must show the Desktop membership preset
(ui, catalog, catalog.write, approve, store, node.replicate, node.execute,
node.takeover) and the separate unrestricted transport admin grant. Each
requires an affirmative decision; a transport invitation is not consent to
membership. The host owns genesis, invitation and redemption. The Desktop
owns its key and signs its endpoint binding. Neither side loads the other's
key. Files cannot stand in for a live authenticated carrier. An interrupted
first enrollment is unavailable; do not overwrite it on retry. A normal
disconnect is not revocation; confirmed retirement withdraws running work.
