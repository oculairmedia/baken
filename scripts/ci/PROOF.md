# Local merge proof

From a clean, committed checkout with current `origin/main`, run `scripts/ci/prove`.
Linux or Git Bash needs Python 3.10+, GNU timeout, the project JDK and Android
SDK and the team's `gradle-slot` on PATH. `PYTHON=python` overrides discovery.
Paste the whole block (including its HTML comment) from `git rev-parse --git-path proof.md`
into the PR description; rerun after every new commit. Verify with
`scripts/ci/prove --check FULL_HEAD_SHA [body-file]`. This is a self-report,
not a signature or evidence against malicious contributors. Keep independent
review and compile. To replay a historical squash, check it out and run the
command with `HEAD^` as its one argument.

Selection reads literal include/project declarations from Gradle Kotlin DSL,
follows reverse edges to a fixed point, and broadens for build changes. API
modules run apiCheck conservatively. Kotlin declaration references select tests
by package/import distance (direct always, expand through four hops while at
most 150 classes). This misses dynamic dependencies, deleted declarations,
generated code, unconventional file names and non-JVM targets. The count is
JUnit XML cases including skipped/cached cases. Both duplicate baselines are
checked by Gradle architectureTest itself, not a separate scanner. Detekt uses
Gradle tasks. Run `python3 scripts/ci/test_prove.py` for the small tests.

## Rollout (last commit only)

| Checks | PR / merge queue / main | Full nightly and manual main |
| --- | --- | --- |
| local proof and independent compile | required | not applicable |
| Android test, shared-multiplatform, detekt, web, docs, APK/R8 and wrapper | remove requirements | full |
| rust-core-pass, FFI and desktop installers with smoke and performance | remove requirements | full |
| PR description and repository policy | unchanged | not applicable |

Before switching, run Full nightly on main for three green nights and rehearse a
failure. Require `nightly-green` on the exact release SHA in release policy,
not on PRs. The PM must allow Actions status writes and signing on trusted main.
The nightly summary enumerates failed jobs, available JUnit failures and
first-parent changes since the last successful main run. For a deterministic
failure run `python3 scripts/ci/nightly_search.py GOOD BAD bash /absolute/repro.sh`.
The runner executes in a disposable checkout; return 0 for good, 1 for the
same failure, anything else for infrastructure errors. At most ten midpoint
runs (30 minutes each); use a timed gradle-slot in Gradle reproducers.
