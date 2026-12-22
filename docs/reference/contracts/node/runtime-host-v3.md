# Runtime host v3: new managed launches

Scope: newly provisioned managed server and Desktop pairs only. Inherits
[runtime-host-v2](runtime-host-v2.md) and [pairing-enrollment-v1](pairing-enrollment-v1.md).
Fixture: `runtime-host-v3.json`. No wire or advertisement change. This contract does not authorize
migration, old launcher access, or production activation.

## N1. Select the provisioned lane, not the process flags

A matched installer identifies a new managed launch by its private durable provisioning record,
never by the presence of a bundled binary, an own-child flag, a peer label, an enrollment file
alone, or a missing reservation. Restart is an explicit managed lane, even if its reservation is
lost. Only that lane defaults to embedded ALWAYS_ON (owned child) or DESKTOP (process lifetime),
without core diagnostic flags. A legacy, never-managed external WebSocket remains an external
bridge; a legacy owned child does not become managed. Managed and legacy roots must remain
disjoint. No installer or diagnostic command may convert a live split service.

## N2. One startup path, or unavailable

The managed launch must validate the v2 reservation, private and exclusive root, matched
launcher/library/child, verified live signed enrollment with the intended execution role, and
the child-only environment boundary before proceeding. Put the pinned generation, placement gate,
ledger and cron fence in place before accepting work. Opt-out, lost reservation or store,
stale/revoked membership, duplicate startup, missing core, incompatible or downgraded
launcher/child, or failed child launch means unavailable. Never run the same backend in legacy
mode on failure. Restrict old binaries and direct access to the child at the deployment boundary;
an on-disk record is not a security boundary.

The packaged wrapper and Desktop legacy launchers refuse a canonical backend whose parent
contains the v2 `writer-v2` reservation, before opening that backend. This guard is additive;
absent markers are not proof of legacy status and must never be used to select the provisioning
lane. App Server-only secrets must never enter the wrapper's environment; the existing split
deployment and its environment separation stay unchanged.

### N2a. Isolated Linux provision and reopen

The approved fixture coordinator explicitly chooses `provision` once for a new private root,
then `reopen` for every subsequent attempt. It checks live PE-4 authority at each launch; the
worker pins the exact bootstrap bytes, canonical backend, and local core identity. The native
startup still checks the signed membership and newer entries in the live store. Any change to
bootstrap bytes requires separate recovery; do not replace a revoked or stale grant with a
snapshot. Reopening never creates a missing key, backend, reservation, or native store.

A persistent OS file lock serializes cooperative launches. A durable dirty marker must exist
before any child or native writer is allowed to start. Only a completed running generation
whose native core and owned child stopped can publish a clean receipt and remove the marker.
The receipt identifies the existing backend, native SQLite store and genesis file. A crash,
failed start, lost receipt or changed store is unavailable even if the OS released the lock.
Use a fresh cron generation for each acquired owner. An orphaned or ambiguous generation
requires explicit recovery, not automatic lock takeover. Older launchers remain outside the
private root; the version gate can't constrain a binary that doesn't implement it.

The isolated launch has no operator core flags. App Server provider configuration enters
only the child, never the worker's environment. This does not install a packaged launcher.

### N2b. Live coordinator admission for the new Linux pair

Before either pair member can provision, reopen, or hand its writer to the runtime, the
in-process coordinator must hold a one-use admission for that attempt. It binds the exact
live PE-4 route session, verified committed receipt and bootstrap bytes, genesis owner core
and enrolled Desktop core, canonical private root, member role, and operation. It expires
within 30 seconds; a reconnect requires fresh admission even when its receipt is unchanged.
The coordinator rechecks the live route and current inventory at open and handoff. A failed
handoff cannot expose a writer and leaves any begun generation dirty. Do not serialize
admission in arguments, environment, files, or an IPC grant. An external child is started
by the admitted coordinator, not entrusted to reopen the root from launch parameters.

This is a startup and handoff gate, not a Desktop-presence lease for a running server.
Ordinary disconnect invalidates unused admissions and blocks new pair launches, without
stopping an already admitted server. Confirmed membership withdrawal is different: it
invalidates admission, and the pair coordinator withdraws affected running work. It does
not add a Desktop requirement to standalone server launches. A denial never selects a
legacy path. The `managed_admission` vectors are isolated N2b acceptance, not activation.

### N2c. Packaged Linux managed trial (explicit opt-in)

The `app-server-managed-trial-v1` subcommand reads one bounded installer request
from a private inherited input pipe. The trusted same-user parent selects `provision`
or `reopen`, a canonical private pair directory, the expected host and Desktop core
IDs, and pinned native library and owned-child assets. The wrapper derives disjoint
managed roots; no ambient fallback, symlinks, old roots, or secrets in argv. The
parent is trusted to isolate the trial, not to grant a writer. The private output
pipe returns the loopback enrollment ticket; the input pipe then carries the peer
proof. The wrapper verifies the actual live connection and committed enrollment
before acquiring the writer. No ticket or proof is logged. Disconnect after handoff
does not stop ordinary running work. Legacy commands are unchanged.

The trial request is nine newline-terminated ASCII fields (each shorter than 4096
bytes): `runtime-host-v3-trial-v2`, operation, pair directory, host core ID, Desktop
core ID, native library path, library SHA-256, child executable path, child SHA-256, real letta.js entry path and entry SHA-256.
IDs and digests are lowercase 64-character hex. Both inherited protocol descriptors
must be pipes. The enrollment endpoint uses `baken/managed-trial/1`, direct loopback
only with relays disabled. After receiving its ticket, the installer writes the
Desktop core ID and binding signature as two further lines and connects the live
peer. `managed-trial-ready-v1` is emitted only after the owned child, native core,
placement gate and node service have started. The installer waits for this exact
marker, not an incidental library startup line, and does not persist the protocol
pipe. The installer writes `stop` to request
an orderly shutdown; a zero process exit and the clean root receipt confirm it.
EOF or malformed control input fails closed and leaves the generation dirty.
The child receives a cleared environment plus explicit runtime settings, PATH and
an isolated HOME; it does not inherit operator provider credentials. This protocol
is opt-in trial tooling, not a service installation or production activation.

## N3. Desktop diagnostic precedence

The `baken.coreNode` system property takes precedence over `BAKEN_CORE_NODE`. On the legacy
path, `off`, `false`, and `0` are explicit opt-outs (case-insensitive after trimming) and suppress
the diagnostic slice too. `identity` or `network` selects the process-lifetime lifecycle and
suppresses the slice, even when the lifecycle cannot start. Otherwise the existing explicit slice
request is the only way to start the slice; no flags on a legacy root start neither. A managed
launch never falls back to a diagnostic slice. Selecting a path is not evidence that its core or
runtime is ready.

## Fixture and activation status

`desktop` rows are legacy start precedence vectors; counters refer to attempted activation, not a
ready writer. `legacy_guard` rows cover the packaged wrapper's preflight. `managed` rows are
acceptance vectors for the matched provisioner and restart gate, not proof that those paths exist.
N2a applies to the isolated Linux launcher; N2c reuses PE-4 on the bounded loopback
carrier for explicit packaged trials only. Do not enable packaged defaults until the matched installer and packaged
launchers consume the same prerequisites and pass restart and failed-child cleanup.

### N2d. Matched local enrollment entry

The additive `managed-pair-host-v1` and `managed-pair-desktop-v1` commands
use private installer pipes and a direct authenticated loopback connection.
Both read an existing canonical private installer directory, followed by
`approve-desktop-membership` and `approve-unrestricted-transport` (separate
lines). Each creates its own fixed new subdirectory; neither overwrites
existing state. The Desktop reports its shell ID; the parent supplies it to
the host and passes the host ticket to the Desktop. Only that pinned peer
may redeem. The invite bearer and signed binding travel on the connection,
not in a file or argument. The host reports committed public IDs, not a
writer grant. Every writer launch still needs a fresh live admission.

The packaged `managed-pair-install-v1` parent performs this exchange. Its
private input supplies the canonical private installer directory, followed
by the two exact affirmations in prompt order. It launches both matched
roles with a cleared environment, forwards only the public shell ID and
loopback ticket and emits `managed-enrolled HOST_ID DESKTOP_ID` only after
both children exit successfully. Failure never selects a legacy command.
