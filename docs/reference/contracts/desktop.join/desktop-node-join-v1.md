# Desktop node join v1

Semantic contract, not a registered admin RPC. One host and one active Desktop slot suffice for v1. Key records by genesis, slot generation and both public IDs, never by display name. Keep retired generations. Recommend multiple independent slots later, after authority verification covers concurrent heads; do not model all future devices as one replaceable PC.

## Admission and recovery (A)

1. Host owner confirms the exact DesktopOffer (both unrestricted ADMIN_FULL pairing and group rights). Reserve an empty slot durably before showing a one-use invite (default five minutes). PC verifies the invited host shell identity and pins the expected genesis and owner via the trusted invitation. Generate distinct shell and core keys locally under B's private root. Never transfer keys, provider secrets or personal backend files.
2. Redeem on the authenticated shell connection. Persist consumption and endpoint/paired-at pin before admission. On ambiguous crash reconcile the exact pairing inventory; never reissue a consumed secret. A second redemption conflicts. With no provable pin fail closed and require explicit owner cleanup. Ordinary phone pairing is not admission.
3. DesktopClaim carries genesis, NodeCoreBinding and nullable cursor. Verify the core signature over the actual remote shell binding, current unscoped rights, role and consent; invalid signature gives INVALID_PROOF. Pin the core before signing. Host genesis owner signs the DesktopNode add against verified current history. Persist the signed operation before publishing it. Under the slot lock recover by exact op/subject from durable state, never append a second add on retry. Conflicting histories block progress.
4. Send the signed genesis and complete ordered membership history through the add, not host paths. PC checks host shell/core binding, pinned genesis signer, all operations, heads, current capabilities and own identity with native verification before atomically installing bootstrap and receipt. Host and PC each persist the verified receipt before exposing a live grant. Lost acknowledgement: resume the same pairing, re-prove both identities and reconcile the committed add ID (cursor); null only for initial or unfinished join. A previously consumed invite is never a resume credential. Retransmit the same verified history if needed. Missing established store is not permission to provision again.
5. Grant is local, bound to a live DesktopSessionEpoch, not serialized. On disconnect, supersession or revocation immediately invalidate it and close the link. A receipt survives, authorization does not. Resume checks current inventory and revocations even if the cursor matches. Signed membership is durable, not a five-minute lease.
6. Occupied, even dormant: reject replacement. Owner must first move back and verify no outstanding placement, pending write or unresolved handoff, then explicitly retire the exact old record. Fence, withdraw, persist retirement intent, sign and apply revoke, verify it in current membership, remove pairing and retain tombstone. Crash resumes retirement only. Deny stale sessions and old identities. Never erase history or assume an offline PC erased its replica. Block new admission until revocation is verified; the present genesis-only DesktopAuthority must be extended, not bypassed.

**Rights.** Replica execution needs `store`, `node.replicate`, `node.execute`. A cooperative Move does not need `node.takeover` (core-placement/src/judge.rs). DesktopNode also grants takeover, UI, catalog, catalog.write and approve (core-membership/src/capability.rs). Current Desktop admission cannot subtract rights from that preset; ReadOnly cannot execute. No per-agent membership restriction is promised. Do not initiate failover or takeover in this mode.

## Link and readiness (C)

Only explicit managed LAN mode binds a selected LAN interface and fixed configured UDP port (1..65535) per core. Exchange literal direct addresses and core peer IDs over the authenticated session; verify against current membership, reject wildcard destinations, changed IDs, relays and discovery fallback. Keep ordinary managed trial loopback by default. Shell pairing uses separate ports and IDs; App Server stays loopback. Pixel needs separate paired routes to both shells; attach the current holder's conversation feed after placement changes.

First unmet gate wins per agent and epoch. Unknown or stale evidence fails its gate. Recheck on selection and immediately before move commit; readiness never replaces the placement protocol.

| State | Reason shown / requirement |
|---|---|
| NOT_ADMITTED | Join or renew permission for this computer. No verified active membership. |
| NOT_LINKED | Reconnect this computer. No current grant, direct authenticated link or usable paired shell route. |
| WRITER_UNAVAILABLE | Start or recover the desktop runtime. No clean fenced writer generation. |
| NOT_CAUGHT_UP | Syncing conversation and memory. Require source checkpoint, ordered history and memory tip plus agent state and binding. |
| RUNTIME_MISMATCH | Match Letta Code and patches. Require exact version and applied patch digest, not patch count. |
| PROVIDER_UNAVAILABLE | Check model access. Require an authorized successful probe for the bound profile/model on this PC, not just local health. Never submit an agent turn as a probe. |
| READY | Offer Run on. All checks current. |

## Stop and loss (B + C)

On Quit withdraw readiness, fence new turns and schedules, drain or explicitly cancel active work, checkpoint, stop the owned tree and seal only after verified exit. Sleep or network loss withdraws availability and fences on detection; a running request may already have executed. Power loss leaves a potentially dirty generation. None moves ownership. Show unavailable or outcome unknown, never auto-take over, replay a turn or resubmit a queued send. On wake/restart recover the same root, reconcile accepted request IDs, durable feed and placement epoch with the peer, and refresh every gate. Ambiguity stays fenced. Return by explicit cooperative move only.

## Independent implementation lanes

Paths relative to sharedLogic data/node unless noted. Interfaces in join/DesktopJoin.kt are frozen. Each lane owns corresponding tests under its own package.

| Lane | Exclusive files | May assume | First red test |
|---|---|---|---|
| A | core/enrollment/Desktop{Enrollment,Admission,Authority,Slot,Route}.kt, membership/PairingEnrollment.kt, managed/ManagedPairEnrollment.kt, wrapper ManagedFirstCommand.kt | B supplies private storage; C supplies authenticated connection facts | Dormant slot refuses join; crash after revoke permits only verified replacement, old resume denied. |
| B | managed/Managed{WriterRoot,PairProvisioner,TrialLauncher}.kt, managed/windows/*, desktop Desktop{CoreRuntime,BundledRuntimeNode,StartupPrewarm}.kt | A supplies verified grant; C invalidates generation on loss | NTFS private root with spaces reopens after Quit; surviving grandchild prevents clean seal. |
| C | core/runtime/HeadlessCoreNetwork.kt, core/CoreIdentityProcess.kt, managed/ManagedTrialHost.kt, link/*, wrapper ManagedTrialCommand.kt | A supplies current grant and pins; B supplies fenced runtime and stop | Two direct peers: stale checkpoint blocks selection, then wrong digest, failed provider and disconnect each remove readiness. |

`commonTest/resources/contracts/desktop.join` examples use synthetic opaque signatures and envelopes, not valid cryptographic vectors. Admission cases show post-state; replay repeats consumed redemption, resume proves a fresh session. Round trips check shape, not enforcement.
