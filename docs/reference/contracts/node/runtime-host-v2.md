# Runtime host v2: managed scratch admission

Status: frozen for the isolated host / Desktop trial, **not enabled by this specification**.
Fixture: `runtime-host-v2.json`. Inherits [runtime-host-v1](runtime-host-v1.md) except as below.
No change to RPCs, cron line format, placement election or the default launch.

## M1. Scope and lifetime (RH-1, RH-2, RH-13)

A matched launcher provisions two new, disjoint, private roots. Before either writer starts or
an adoption is attempted it durably reserves **each entire backend** for managed execution,
including its future replicas. Persist the canonical backend identity, constellation and local
core identity outside the replaceable core store. The launcher must distinguish an approved
fresh root from a missing or unreadable reservation on restart. Never infer legacy mode from
absence of a marker. Do not reuse a diagnostic store, copy an identity, create a replacement
genesis, or accept an external App Server. An old launcher or standalone runtime must not have
access to these roots. A reservation alone cannot fence an old binary.

Require exclusive writer ownership, verified active signed membership with execution permission,
matched host and child patches, live ledger and cron fence before opening admission. No public
or direct route to the child may bypass the host. Off, lock conflict, missing library, lost
store, downgrade or failed start means unavailable, not standalone. On stop deny new starts
first; retain the fence through drain and child exit. A crash does not release managed scope.
RH-13 and the v1 ungoverned default remain unchanged for separate, never-managed backends.

## M2. One decision at use (RH-3, RH-4)

Check local chat, relayed input, queued/manual dispatch and scheduled work at admission and
again under the live turn lease before execution. A missing or changed authenticated session,
writer generation, ledger or running core invalidates even a successful read. A managed agent
with no placement (including pre-adoption) is **unavailable**, never ungoverned. Explicit
scratch creation and adoption are administrative operations, not turns. Retain RH-3a for
in-flight work. Only the authoritative active gate for this holder can admit; keep v1 refusals
for moving and non-holder placement. On ambiguous handoff or restart stay unavailable until
membership, placement and local writer have been reconciled. No resend, election or force.

For the managed scheduler, missing/dead announcements (RH-3b.1), wrong session, unsupported
patch or unanswered checks must skip, not admit. A stale child cannot replace a live session
or settle its occurrences. Keep RH-3b's separate admit and start checks and quiesce ordering.

### M2a. Isolated scheduler generation

The isolated launcher pins one fresh lowercase UUID v4 to the host fence before it serves,
and supplies it **once** to the owned child as `BAKEN_SCRATCH_CRON_SESSION`. This is a
process generation, not an authorization token. The existing loopback token is still required.
The child sends that generation as the existing `session` on every request. A mismatched
`admit` or `start` skips as `placement_unavailable`; a mismatched `settle` is denied without
modifying live occurrences. The pinned generation cannot roll over; a replacement needs a
new host fence and a new generation after drain. No generation goes into the announcement,
profile files, logs or replicated state.

Absent input retains v1 only on the separate unmanaged launch. A present but invalid input,
missing backend, or absent/dead announcement on a managed launch skips both queue and start.
The isolated launcher must not spawn without the generation or reuse it on a child restart.
The `scheduler` vectors supply non-secret example generations for cross-reader tests.

## M3. Trial evidence

Use the existing unrestricted paired admin methods. Verify the selected pair's endpoint bindings,
features and `node.profiles.bound` independently. Only portable profile IDs cross nodes. Confirm
adoption once; raw model conversion needs separate consent. Require a clean export, current
online offer with non-null successful check, and authoritative prepare. Issue `node.agent.move`
once; require the old route's redirect and new route's active placement to agree on a strictly
newer epoch. Explicitly attach before sending. Compare agent, conversation, ordered message
prefix and memory tip before one scripted turn. Reverse only on fresh authorization with the
same checks and the appended turn intact. No automatic cleanup.

## Fixture interpretation

`admission` rows start with a matched managed active writer; `fault` changes one condition.
`decision` applies to local, remote, dispatch and both scheduler checks. `unavailable` maps to
`placement_unavailable`; `moving` and `not_holder` retain RH-3 placement and RH-3b.3 skip
reasons. `legacy_off` alone describes a separate v1 backend. `old_peer` means a v1-only writer
attempting to serve managed data, not a ban on read-only viewers. Test both the host and the
scheduler against these cases before activation. `pair` contains synthetic public node.info
vectors for two test dials, not signed co-membership, grants or an instruction to dial them.
