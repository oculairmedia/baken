#!/bin/bash
# fast-rules.sh [worktree]: GitHub's quick source rules, all of them, without Gradle. rc=1 if any fails.
cd "${1:-.}" || exit 2; cd "$(git rev-parse --show-toplevel)" || exit 2; bad=0; L=$(mktemp); trap 'rm -f "$L"' EXIT
run(){ n=$1; shift; if timeout 120 "$@" > "$L" 2>&1; then echo "ok $n"; else bad=1; echo "FAILED $n"; grep -iE 'error|fail|grew|exceeds|new entry|cap |\.kt:[0-9]+:[0-9]+: |rules changed|stale' "$L" | head -4 | cut -c1-200; fi; }
for r in parity_gates package_headroom id_ratchet iroh_ratchet clean_arch check-kdoc-hygiene check-wire-contracts check-vendored-iroh-native check-api-package-coverage docs-freshness-check; do [ -f scripts/ci/$r.py ] && run $r "${PYTHON:-python3}" scripts/ci/$r.py; done
for r in baseline-ratchet-guard tree-hygiene; do run $r "${PYTHON:-python3}" scripts/ci/$r.py --diff-base "${BASE:-origin/main}"; done
run platform-ui-gate bash scripts/ci/platform-ui-gate.sh --enforce
run documentation-index "${PYTHON:-python3}" scripts/docs/documentation-index.py --check
long=$(git diff --name-only --diff-filter=d "${BASE:-origin/main}"...HEAD -- '*.kt' | while read -r f; do awk -v f="${f##*/}" 'length($0)>140{print f":"NR}' "$f"; done); [ -z "$long" ] && echo 'ok line length' || { bad=1; echo "FAILED line length $long"; }
exit $bad
