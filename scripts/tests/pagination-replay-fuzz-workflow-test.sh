#!/usr/bin/env bash
# Regression tests for pagination-replay-fuzz workflow and campaign param resolver.
set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
WORKFLOW="$ROOT/.github/workflows/pagination-replay-fuzz.yml"
RESOLVER="$ROOT/scripts/fuzz/resolve-pagination-replay-campaign-params.py"

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

[[ -f "$WORKFLOW" ]] || fail "missing workflow $WORKFLOW"
[[ -f "$RESOLVER" ]] || fail "missing resolver $RESOLVER"

if grep -qE '\$\{\{.*github\.event\.inputs' "$WORKFLOW"; then
  if grep -qE 'run:.*\$\{\{.*inputs\.' "$WORKFLOW"; then
    fail "workflow must not interpolate workflow_dispatch inputs into run: shell lines"
  fi
fi

grep -q 'permissions:' "$WORKFLOW" && grep -A2 'permissions:' "$WORKFLOW" | grep -q 'contents: read' \
  || fail "workflow must use contents: read"
grep -q 'pull_request_target' "$WORKFLOW" && fail "pull_request_target is forbidden"

grep -q '23 6 \* \* \*' "$WORKFLOW" || fail "expected UTC schedule 23 6 * * *"
grep -q 'paginationReplayFuzzCampaign' "$WORKFLOW" || fail "workflow must invoke paginationReplayFuzzCampaign"
grep -q 'test -s campaign/fuzz-manifest.json' "$WORKFLOW" || fail "workflow must fail closed when manifest missing"

BUILD_GRADLE="$ROOT/android-compose/sharedLogic/build.gradle.kts"
grep -q 'jvmArgumentProviders' "$BUILD_GRADLE" || fail "sharedLogic build must wire fuzz campaign JVM args via jvmArgumentProviders"
grep -q 'FuzzCampaignJvmArguments' "$BUILD_GRADLE" || fail "sharedLogic build must declare FuzzCampaignJvmArguments provider"
if grep -q 'notCompatibleWithConfigurationCache' "$BUILD_GRADLE"; then
  fail "sharedLogic build must not disable configuration cache for paginationReplayFuzzCampaign"
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

python3 "$RESOLVER" --kind pr-smoke --out "$TMP/pr.env"
# shellcheck disable=SC1090
source "$TMP/pr.env"
[[ "$FUZZ_CAMPAIGN_SEED_COUNT" == "2" ]] || fail "pr-smoke seed count"
[[ "$FUZZ_CAMPAIGN_SCENARIOS_PER_SEED" == "3" ]] || fail "pr-smoke scenarios"
[[ "$FUZZ_CAMPAIGN_EXPECTED_TOTAL" == "24" ]] || fail "pr-smoke total cases"

python3 "$RESOLVER" --kind nightly --utc-date 2026-10-27 --out "$TMP/nightly.env" --json-summary "$TMP/nightly.json"
# shellcheck disable=SC1090
source "$TMP/nightly.env"
[[ "$FUZZ_CAMPAIGN_SEED_COUNT" == "32" ]] || fail "nightly seed count"
[[ "$FUZZ_CAMPAIGN_SCENARIOS_PER_SEED" == "200" ]] || fail "nightly scenarios"
[[ "$FUZZ_CAMPAIGN_EXPECTED_TOTAL" == "25600" ]] || fail "nightly total cases"

if python3 "$RESOLVER" --kind manual --seed-base 1 --seed-count 0 --scenarios-per-seed 1 --out "$TMP/bad.env" 2>/dev/null; then
  fail "manual resolver must reject seed_count=0"
fi

if command -v actionlint >/dev/null 2>&1; then
  actionlint "$WORKFLOW"
fi

echo "PASS pagination-replay-fuzz-workflow-test"
