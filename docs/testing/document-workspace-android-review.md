# Android current-canvas document review

Status: Source wired for review; native compilation, Kotlin tests, generated API snapshots and Pixel9Pro review are pending the PM build slot and independent review. This is not packaged-build acceptance.

Workspace: `/opt/stacks/letta-mobile/.letta/worktrees/n2stx-document-workspace`, base `008895b79782ec62025987184f2c8dcd3ee32352`. The pre-existing task58 `NotebookNoteSession.kt` cleanup is preserved. No picker worktree content is copied.

## User path

1. Open an agent's panel and its **Canvases** section. Tap an existing board. This uses the existing `onOpenCanvas` → `openCanvasById` → `CanvasRoute` → `CanvasScreen` route.
2. Tap **Local note** in the canvas header, beside its actions. The shared modal opens the actual notebook Markdown for that canvas. The underlying board stays mounted.
3. Edit the note, optionally use **Save**, and tap **Close document** or use Android Back. Both await `DocumentWorkspaceController.close()` and its existing `NotebookNoteSession.prepareClose()` barrier. Escape and an outside tap take the same path. A failed barrier retains the modal and draft; resolve the source failure and retry.
4. Open **Local note** again to review persisted text. **References** shows an explicit unavailable state, and the modal explains that reference navigation awaits notebook identity correction.

An absent mapping or refused initial open shows an unavailable state and remains dismissible without creating a document. If a newer board layout makes a write unsupported, the existing backend refuses it and keeps the draft open.

## Data and authority

Android DI shares one `NotebookCanvasDocumentStore` and the existing `NotebookLocalStore` between the board and note entry. The JVM/Android factory reuses the canvas store's metadata lookup, then uses the notebook read's actual identity. It never converts `CanvasId` to `NotebookDocumentId`.

Entry requires an explicit ACL with read and write access for `user:${CanvasSession.LOCAL_USER_ACTOR_ID}`, the typed form of the existing local human principal. Public read, index membership, missing ACLs and a matching agent name do not grant editing. Under the existing notebook filesystem lock, the binding rechecks the current semantic mapping and human authority before each backend load, save and flush. `LocalNotebookNoteBackend` retains ownership of CAS mutation and durable persistence; the new factory introduces no save or lifetime policy.

This is a trusted local entry, not a remote grant service. The existing filesystem lock does not serialize independent remote Automerge merges, and this binding does not claim to change that backend contract. Foreign notebook open requests are refused; loaded snapshots of a different identity are rejected before mounting.

## Deliberate limits

- Only the current canvas's local notebook is exposed. The task57 selector/controller and selector persistence are not integrated here.
- There is no fabricated/sample repository, automatic note creation, migration, default-agent completion, or picker/default persistence claim.
- Arbitrary reference targets remain disabled pending compaction-safe identity correction. Fresh entry resolves the current canvas mapping; a mounted note cannot silently redirect writes to a replacement notebook.
- Desktop/browser entry is not activated. Browser JSON/Automerge interoperability remains separate work.
- Native Android compile/test, actual device Back/rotation/keyboard/layout behavior, generated API snapshots and installation remain pending. PM owns integration, independent review, the build slot and the authorized Pixel9Pro install.

## Verification handoff

Non-Gradle verification performed in this workspace: `scripts/ci/quick-check.sh`, the package/import headroom checks, `scripts/tests/ci-policy-scripts-test.sh`, and whitespace/scope review. These checks do not execute Kotlin tests or compile Android.

Added tests awaiting the slot:

- `CanvasNotebookWorkspaceFactoryTest`: gesture-only resolution, exact identity, live-session retention, reference capability, failed durable close and cancelled initial entry.
- `LocalCanvasNotebookWorkspaceTest`: real repository identity/reopen and pre-shutdown durability, foreign notebook refusal, missing/public-read/agent-only ACL refusal, revoked ACL reads/saves/flushes, and retained drafts.
- `DocumentWorkspaceTest`: shared header entry, refused modal dismissal, durable retry through the same session and dismissal after an unavailable initial entry.

Once the PM grants the slot, run the repository's sharedLogic/sharedUI/desktop and Android gates with the configured JDK/Android SDK. Refresh API snapshots from compiler output on Linux and Windows as documented in [API documentation](../development/api-documentation.md#public-api-review-contract), then run `apiCheck`. At minimum the changed-module verification includes:

```bash
cd android-compose
./gradlew --no-daemon :sharedLogic:jvmTest :sharedUI:jvmTest :desktop:test
./gradlew --no-daemon :app:compileRootDebugKotlin :app:testRootDebugUnitTest
./gradlew --no-daemon :sharedLogic:apiDump :sharedUI:apiDump apiCheck
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew --no-daemon detekt -Parchitecture.strict=true
```

Regenerate the docs index after staging this new document. No Gradle, commits, pushes, device operations, secrets, tracker updates or child agents were used for this source pass.
