#!/usr/bin/env bash
# The PR-description policy checks, run by .github/workflows/pr-body-policy.yml (fast feedback
# on every description edit) and by the required `test` aggregate in android.yml (the merge gate).
# One script so the two can never drift apart. Every check reads the description live through the
# API, never the event payload, so a re-run after an edit sees the new text.
#
# Env: GH_TOKEN, GITHUB_REPOSITORY, PR_NUMBER, PR_AUTHOR, BASE_SHA, BASE_REF.
# Runs every check even after one fails, so a single run lists every missing line.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
if (( $# )); then
  if [[ $1 != --body-file || $# -lt 2 || $# -gt 3 ]]; then
    echo 'Usage: pr-body-policy.sh --body-file DRAFT [BASE_REF]' >&2
    exit 2
  fi
  PR_BODY="$(cat -- "$2")"
  unset PR_AUTHOR
  cd "$ROOT"
  BASE_SHA="$(git merge-base HEAD "${3:-origin/main}")"
else
  cd "$ROOT"
  if ! git rev-parse --verify -q "${BASE_SHA}^{commit}" >/dev/null; then
    git fetch --no-tags origin "${BASE_REF}:refs/remotes/origin/${BASE_REF}" 2>/dev/null \
      || git fetch --no-tags origin "${BASE_REF}"
  fi
  # A failed read must not look like an empty (or stale) description.
  PR_BODY="$(gh api "repos/${GITHUB_REPOSITORY}/pulls/${PR_NUMBER}" --jq '.body // ""')"
fi
export PR_BODY
# The live read is authoritative, including when it is empty: every guard falls back to the
# triggering event's (possibly stale) body when PR_BODY is empty, so the event is hidden from them.
unset GITHUB_EVENT_PATH

set +e
status=0
echo "::group::Shared implementation searched"
bash scripts/ci/agents-policy-check.sh --require-shared-search || status=1
echo "::endgroup::"
echo "::group::Web bundle ceiling raises"
python3 scripts/ci/web-bundle-raise-guard.py --diff-base "$BASE_SHA" || status=1
echo "::endgroup::"
echo "::group::Test weakening"
python3 scripts/ci/test-weakening-guard.py --diff-base "$BASE_SHA" || status=1
echo "::endgroup::"
exit "$status"
