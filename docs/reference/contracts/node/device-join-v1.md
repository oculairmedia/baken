# Managed device join v1

Frozen by the PM on 2026-12-27 (letta-mobile-5fjpt), not shipped. DJ-6 lists what the owner still decides; until then the defaults there apply. `move_end_to_end/narrow.rs` proves that the three rights are enough for an ordinary move both ways on an in-process network. Fixture: `device-join-v1.json`.
Reuses [pairing enrollment](pairing-enrollment-v1.md) PE-1 through PE-3 except the grant gate for a separate opt-in
carrier. Does not relax PE-4 local mode. H is the existing genesis owner, D one managed Desktop;
neither a phone pairing nor running an ordinary Desktop starts this flow.

## DJ-1. Inventory at ee888251b7

Kotlin basenames below are under `android-compose/sharedLogic/src` except commands in
`android-compose/iroh-wrapper-cli`; Rust paths relative to `core/crates`.

- `ManagedFirstCommand.kt:42` invokes both installer roles. `ManagedFirstEnrollment.kt:39`
  creates a new pair and genesis, binds loopback, checks expected shell, sends invite secret,
  reads secret/core/signature, redeems and resumes before committed/received; Desktop at :84
  rejects relay/non-loopback. Not join to an existing host. `IrohPairingService.kt:338` defaults to 5 min.
- `DesktopEnrollment.kt:53` confirms the offer; :70 redeems; :84 resumes; :105 guards live use;
  :121 checks unrestricted admin pairing and time. `PairingEnrollment.kt:50` validates session,
  consent and binding; :72 ensures, commits then routes. `DesktopAdmission.kt:21` pins before
  add, :45 commits conditionally, :57 checks currency. `DesktopRoute.kt:22` activates a watched
  session; :35 guards access. `DesktopEnrollment.kt:128` reconciles inventory; :158 retires on
  removal and :173 retries signing. Unreadable inventory is not evidence of removal.
- `DesktopAuthority.kt:21` separates shell/core; :40 checks designated signer, :42 adds,
  :50 revokes, :57 verifies bootstrap/head/status/preset. `DesktopSlot.kt:55` requires absence;
  :88 publishes immutable genesis/add text. Neither implements multi-generation replacement.
- `ManagedPairEnrollment.kt:33` resumes via local pair files and :66 loopback. Installer-only
  `ManagedTrialHost.kt:57` selects HOST, knows both paths and cancels on retirement.
  Other consumers `ScratchWorker.kt:94` and `FreshSessionRetirement.kt:33` are tests.
  `ManagedPairProvisioner.kt:20` requires disjoint roots; :35 single-use, :41 live and <30 s,
  :64 identity/root/bootstrap checks. `HeadlessCoreNetwork.kt:10` carries key, directOnly,
  membership and validates wildcard IPv4 bind :18. It carries policy, not enforcement:
  `AlwaysOnCore.kt:119` rejects relay peers under directOnly, :215 requires it for managed
  writers and :227 disables relays. `ManagedFirstEnrollment.kt:91` rejects even relay hints.
- Product `NodeControlMethods.kt:233` rechecks scope around presence and calls online checks;
  `MoveTargets.kt:44` and :66 include offline active execute/store nonholders. `MoveChecks.kt:14`
  drops unanswered results. `ExecutionPickerInput.kt:121` and :161 block known refusals, not
  proof of positive readiness. `core-node/src/move_check.rs:196` calls
  `core-placement/src/pipeline.rs:196` (eligibility, store/runtime, profiles, H1, paths).
  No positive live provider probe or joint writer/replica guarantee follows from this list.

## DJ-2. JOIN

| State | Actor and message | Durable record | Next | Refusal examples |
|---|---|---|---|---|
| EMPTY | D generates keys; owners compare IDs, exchange EndpointTicket and approve | D keys, H pins and invite ID | OFFERED | CONSENT_REQUIRED, SLOT_OCCUPIED |
| OFFERED | H secret; D secret/core/signature | H consumed invite, shell and time | PAIRED | EXPIRED, REPLAY, CONFLICT |
| PAIRED | H verifies binding and grant | H admission key | PINNED | INVALID_PROOF, RESTRICTED |
| PINNED | H ensures add | H signed journal | ADDED | CONFLICT, PENDING |
| ADDED | H verifies and publishes; committed, bootstrap | H receipt and chain | COMMITTED | INVALID_CHAIN, PENDING |
| COMMITTED | D verifies, persists, sends received; H rechecks | D pins and chain; live route volatile | ACTIVE | INVALID_CHAIN, ROUTE_DENIED |
| ACTIVE | Either observes disconnect | Keep receipts, withdraw use | SUSPENDED | ROUTE_DENIED |
| SUSPENDED | D NodeCoreBinding; H revalidates | Existing pins and journal only | PINNED then idempotent replay | RETIRED, CONFLICT |

**Grant and disclosure.** D gets exactly `store`, `node.replicate`, `node.execute`; no takeover,
general admin, UI, catalog or approval rights. Transport permits only this enrollment and resume,
not shell commands or admin RPC. Require a distinct policy gate on the new ALPN, never mark
D unrestricted to satisfy legacy PE. Reject any different grant. Existing PE remains unchanged.

`membership-v1` sections on store and replication (lines 140-141) mean a full replica of **every
agent log**, not just agents moved here. Expect history, replicated agent files and blobs,
including tracked memory Git objects and refs where enabled, not arbitrary workspace files.
See `projection-v1` lines 30-36 and `store-v1` lines 19 and 55: local bindings, grants, tokens,
provider credentials and private keys are not transferred as configuration. Secrets already
written into history, memory or replicated files travel with that content. Disclose this before
consent. Joining is not proof of catch-up; revocation cannot erase a retained copy.

**Path policy.** Prefer direct; relay is fallback only. Both enrollment and core transports
keep attempting direct upgrades while relayed. No JOIN, READY, LEAVE or recovery check needs
a direct path: authenticate pinned keys, not addresses. A path upgrade within an authenticated
session preserves it; a new session requires resume. Only the isolated PE-4 launcher and a
direct-path rehearsal constrain the path to test isolation or direct connectivity itself.

1. EMPTY -> OFFERED. D atomically creates separate private shell/core keys in its own empty
   managed root; reopen by pinned IDs only. Never import keys. Owner compares both public IDs
   out of band and confirms exact transport and membership grants separately. D confirms H shell,
   owner core and genesis fingerprints out of band. H serializes slot changes, records pins,
   role, generation and invite ID before sending. Occupied means SLOT_OCCUPIED even if offline;
   complete DJ-4 first. Only one outstanding invite, 300 s exclusive deadline on H.
2. OFFERED -> PAIRED -> PINNED. Use authenticated Iroh, dedicated matched ALPN
   `baken/device-join/1`, no protocol downgrade, public App Server or early data. Use existing
   EndpointTicket out of band. H checks remote shell then sends existing secret frame;
   D checks H then returns existing space-separated secret/core/signature binding frame.
   H atomically consumes once against approved shell/time, persists peer and receipt before
   acknowledgement. Verify binding against actual connection, match approved core and pin
   before signing. Binding alone is reusable, not freshness: require live key-authenticated
   session and current inventory every time. Reject another redemption even with identical bytes.
3. PINNED -> ADDED -> COMMITTED. H uses PE-2 ensure and commit under generation/head CAS,
   journaling exact signed operation before publication. Verify on H and independently on D
   with native membership rules, pinned genesis and owner, unique expected head, linked history
   extending saved cursor, exact grants, no unrelated operations or active second Desktop.
   Do not give D the owner signing key. No route to work until both commits and acknowledgement.
4. COMMITTED -> ACTIVE. One **new response** `bootstrap` between existing `committed` and
   `received`: one IrohFrameCodec UTF-8 frame, genesis ID then LF-separated lowercase hex
   signed envelopes in causal order starting with genesis, no trailing LF. Same prefix as
   `DesktopSlot.kt:104`; include prior adds/revokes. The local handshake only acknowledges;
   separate roots cannot read its file. Enforce <=64 envelopes, <=256 KiB decoded signed
   bytes and <=524416 frame bytes before allocation; no truncated activation. Larger histories
   fail closed pending a future paging version. D verifies, atomically persists chain and pins,
   then sends `received`. H rechecks pins, rights and generation before enabling service.
   Existing core endpoints must independently authenticate as pinned IDs. No new admin RPC.
5. Any disconnect -> SUSPENDED immediately on observation: withdraw route, fence managed use,
   invalidate checks and admissions, retain receipt. Reconnect with same pins on fresh session:
   H sends `committed` only after verification; to distinguish resume from first contact use
   separate ALPN `baken/device-resume/1`, D sends existing NodeCoreBinding JSON first instead
   of redeeming. Repeat steps 2 (proof only) through 4, no duplicate operation. Session replacement
   invalidates earlier completions. Prior retired shell OR core is terminal across invitations.

All control frames except bootstrap <=1024 bytes; malformed/version mismatch closes stream.
30 s whole attempt including ack; no implicit fallback. Errors are local outcomes (fixture),
not new wire replies; close on refusal. PENDING alone retries automatically on fresh session,
full jitter 1,2,4,...30 s ceiling, stop on cancel/retirement. Never log tokens or private keys.
At every crash discard partial frames and volatile permission; recover last atomic journal
under lock. Lost unconsumed invite: invalidate, reconfirm. Ambiguous redemption: reconcile
exact inventory/time with journal or CONFLICT, never consume again. Before durable add retry
pin/ensure; after it replay identical verified bytes, including lost ack. Never truncate history,
replace missing keys, auto-create genesis or steal a writer lock. Reopen only after proving
previous process stopped and fresh live authorization. Errors never authorize by timeout.

## DJ-3. READY(agent, target)

ACTIVE is not READY. Holder uses `node.move.targets` and existing move checks. A matched
responder must turn missing answers into explicit blocking reasons; do not enable on legacy
absence. Keep offline rows informational. Require affirmative evidence for the same agent,
holder epoch/claimant, membership heads, session generation and canonical source tip:

- current admitted authenticated route, online active distinct execute/store replica, no drain;
- compatible store and runtime, all existing preflight checks clear, target applied through
  captured tip with matching memory and no unresolved conflicts;
- target-local profile binding and successful bounded provider probe (no credentials returned);
- exclusive managed root ownership per process, source sole placement writer, destination
  fenced until ordinary move commits. Recheck at dispatch and prepare; never bypass move fencing.

Run checks on picker open and again on tap even if still fresh. Keep rows keyed by ID and
in place; show inline checking or last result marked stale, never flash an empty list. Expiry
only invalidates authorization; leave a recheck action. Coalesce repeated taps, discard late
answers, cancel on close. No periodic probe or background provider call. A tap cannot dispatch
until its new check passes.

Use 10 s total check budget and invalidate at 10 s from start or any changed fact, whichever
first. A refusal preserves existing reason/detail where available; fixture names classify
local gates, not replacement wire enums. Missing evidence blocks; never infer success from presence.

## DJ-4. LEAVE and replacement

Owner confirms exact generation -> DRAINING (durable, block incoming moves; keep only drain
service). Enumerate authoritative placements and pending moves. Settle turns, move held agents
back via normal fenced moves and verify host tips/memory/epochs. Unknown, offline holder or
unfinished transfer: DRAIN_REQUIRED; do not revoke normally or manufacture a second writer.
A dormant nonholder needs no contact if absence of obligations is proven. Unexpected external
revocation denies service immediately even if this strands an agent; require owner recovery.

A local drain gate excludes new local move admission and survives restart. Local records can
prove blockers, but an empty replica (even with the peer online) does not prove emptiness;
normal revoke requires an authenticated, nonce-bound zero-obligation statement at the same
membership head from the member with its durable gate closed.

Under placement and slot exclusion recheck empty, persist RETIRING tombstone, withdraw sessions,
remove transport grant and sign owner revoke referencing current history. REVOKE_PENDING blocks
all use and replacement even without signer. Resume drain intent or finish exact outstanding
revoke on restart; reuse persisted revoke on duplicate leave. Only verified durable publication
to live membership with revoked status and matching head -> RETIRED. Retain pins/history forever;
refuse restored old receipts. No remote wipe promise. Replacement uses fresh keys, consent and
new generation descending from revoke, same genesis and host data; never overwrite old slot.

### Lost holder (owner policy pending)

Show “Holder unavailable; writes blocked”, affected agents, last verified local canonical tip,
epoch, checkpoint time if known, memory completeness and unresolved turns/actions. A verified
replica proves only that prefix, not the lost device's last write or external side effects.
Never replay uncertain actions automatically. Options: wait for verified return and normal
drain (default), or request exceptional owner recovery; never promote on timeout.

Recommended exceptional procedure, disabled until approved and proven:

1. Freeze affected placements. Require explicit confirmation naming device, agents and exact
   restore points with warning that later work may be lost. Without a verified contiguous
   checkpoint including referenced blobs and memory, stay blocked. Reconfirm if scope changes.
2. Persist recovery intent and terminal identity denial. Apply DJ-4 retirement and publish
   verified signed revoke before promotion. Prove old writer exclusion independently: e.g.
   enforced expiring writer authority including offline execution with verified expiry and
   clock bounds, or independently verified shutdown and permanent key destruction. No such
   mechanism is assumed today. Silence, route loss, local revocation or a higher epoch alone
   cannot stop an isolated writer. Without proof remain FENCE_REQUIRED indefinitely.
3. Under placement exclusion, use only an authorized host recovery claim accepted by native
   placement policy. Require a durable newer canonical epoch fencing old writes, verified
   restored state and exclusive writer before execution. If policy cannot progress without
   the lost voter, stay blocked. Restart rechecks every gate; never issue a second claim for
   a committed recovery. Returning retired identities cannot resume, push a stale tail or
   regain placement; quarantine divergent data for separate owner review, no automatic merge.

## DJ-5. Conformance and lanes

Fixture maps one perturbation of successful synthetic H/D to required local result. `admission`
runs now in `DeviceJoinContractTest` against real PE coordinator and binding vectors, temporary
cursor and synthetic port (not native membership). Both adapters must replay all sections:
H injects join/leave decisions and checks durable effects, D injects peer/chain faults and checks
refusal to open; other side must observe no usable route on join failure. For ready, D supplies
facts, H asserts picker and dispatch. In `lost`, start with a missing holder and otherwise
confirmed complete recovery prerequisites. H checks each gate and writer count (zero new
writers on refusal); D attempts stale writes and reconnect after retirement. `picker` uses a
fake clock and counting provider on D; H checks stable rows, no dispatch until fresh success. `crashAfter` kills each side separately after named durable
boundary, expects named recovery action and final normal outcome with one add/revoke per
generation. `join`, `ready`, `leave`, `crashAfter` are future integration vectors, not skipped tests.

First test of A, before enabling any implementation: on synthetic pairs with exactly the three
rights and enrollment-only transport, prove signed admission, resume, full log/blob sync,
positive checks, fenced move both ways, execution and revocation. Assert denial of admin and
D takeover. On failure stop and report the missing right and failing operation; never widen.

Parallel after owner review (new files named here denote ownership, not existing implementations):

- A: DesktopAuthority/Admission/Slot/Enrollment/Route, core-membership and new generation journal.
- B: new DeviceJoinCarrier and DeviceJoinCommand, ManagedPairEnrollment, installer UX; mock A first.
  Separate the network path from ManagedFirstEnrollment loopback checks; keep PE-4 isolated.
- C: ManagedPairProvisioner, ManagedWriterRoot, ManagedTrialHost, HeadlessCoreNetwork and new
  Desktop launcher and AlwaysOnCore managed relay policy; consume A/B live handle, separate platform/key adapters from carrier.
- D: MoveChecks, NodeControlMethods, ExecutionPickerInput, move_check.rs and provider adapter;
  consume C readiness handle. E: new DeviceJoinProcessTest and fixture runners in parallel.

First integration after A-C: two independent JVM processes, distinct temporary homes, stores,
keys and ports, direct loopback only, public pins/ticket via harness, no shared pair directory.
Join running synthetic host, kill after add, reconnect, verify identical head and single writer.
With D and fake provider, withhold replica then probe, verify disabled then enabled, move a copy
out and back, compare memory and epochs, retire, restart, reject old identity, replace. Windows
LAN, phone pairing/control and firewall policy require separate later proof.

## DJ-6. Owner decisions before enablement

- Loss: wait by default; recommend exceptional confirmed recovery only with proven fencing
  and native policy approval, otherwise accept unavailability rather than risk two writers.
- Topology: recommend one replaceable Desktop, durable until revoked, no forced offline takeover.
  Authorize dormant retirement separately after copy rehearsal; decide retention of residual data.
- Connectivity: recommend opt-in matched releases, separate phone grant and LAN first
  rehearsal; direct preferred with relay fallback and continuous upgrade attempts. Approve pin comparison UX and network scope before deployment.
- Availability/cost: recommend fail closed on partition, no unattended recovery, non-billable
  provider probe only; approve deadlines and probe policy before enabling real credentials.
