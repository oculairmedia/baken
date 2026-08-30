#!/usr/bin/env bash
# Persistent watcher: emit one line per PR whose CURRENT-HEAD CI state transitions.
# Attribution rule (SOP §27): only runs whose headSha == PR headRefOid count.
# Rollup check entries are untrusted here (stale-wave contamination proven 2026-08-30).
set -u
cd /opt/stacks/letta-mobile
PRS="1391 1392 1393 1394 1395 1397 1398 1399 1400 1402 1403 1404 1405 1406 1407 1408 1409 1410"
declare -A LAST

classify() {
  local n="$1"
  local head branch
  head=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null) || { echo "ERR"; return; }
  branch=$(gh pr view "$n" --json headRefName --jq .headRefName 2>/dev/null) || { echo "ERR"; return; }
  local mergeable
  mergeable=$(gh pr view "$n" --json mergeable --jq .mergeable 2>/dev/null)

  # Android APK CI run on current head (latest attempt)
  local apkline
  apkline=$(gh run list --branch "$branch" --limit 25 --json headSha,name,databaseId,status,conclusion,attempt \
    --jq '[.[] | select(.headSha == "'"$head"'" and .name == "Android APK CI")] | sort_by(.attempt) | last | (.status + "/" + (.conclusion // "-") + "/" + (.databaseId|tostring))' 2>/dev/null)
  [ -z "$apkline" ] && apkline="missing/-/0"
  local apk_status apk_concl apk_id
  apk_status=${apkline%%/*}; local rest=${apkline#*/}; apk_concl=${rest%%/*}; apk_id=${rest#*/}

  # perf-gate run on current head
  local perfline
  perfline=$(gh run list --branch "$branch" --limit 25 --json headSha,name,status,conclusion,attempt \
    --jq '[.[] | select(.headSha == "'"$head"'" and .name == "Android Perf Gate")] | sort_by(.attempt) | last | (.status + "/" + (.conclusion // "-"))' 2>/dev/null)
  [ -z "$perfline" ] && perfline="missing/-"

  local state="APK:${apk_status}/${apk_concl} PERF:${perfline} MERGE:${mergeable}"

  if [ "$apk_status" = "completed" ] && [ "$apk_concl" = "success" ] && [ "${perfline#*/}" = "success" ]; then
    # Verify required jobs individually (test, shared-multiplatform, build-apk-pass)
    local jobs
    jobs=$(gh run view "$apk_id" --json jobs --jq '[.jobs[] | select(.name=="test" or .name=="shared-multiplatform" or .name=="build-apk-pass") | .name + "=" + (.conclusion // "?")] | join(",")' 2>/dev/null)
    if echo "$jobs" | grep -q 'test=SUCCESS' && echo "$jobs" | grep -q 'shared-multiplatform=SUCCESS' && echo "$jobs" | grep -q 'build-apk-pass=SUCCESS'; then
      if [ "$mergeable" = "MERGEABLE" ]; then
        state="ALL_GREEN jobs=[$jobs]"
      else
        state="GREEN_BUT_${mergeable} jobs=[$jobs]"
      fi
    else
      state="APK-SUCCESS-BUT-JOBS:[$jobs]"
    fi
  elif [ "$apk_status" = "completed" ] && [ "$apk_concl" != "success" ]; then
    state="APK_FAILED:${apk_concl} PERF:${perfline} MERGE:${mergeable}"
  fi
  echo "$state"
}

echo "monitor-start PRs: $PRS"
last_qdepth=""
tick=0
while true; do
  qdepth=0
  for n in $PRS; do
    s=$(classify "$n")
    if [ "${LAST[$n]:-}" != "$s" ]; then
      echo "PR#$n $s"
      LAST[$n]="$s"
    fi
    case "$s" in *APK:queued*) qdepth=$((qdepth+1));; esac
  done
  tick=$((tick+1))
  if [ "$qdepth" != "$last_qdepth" ] || [ $((tick % 12)) -eq 0 ]; then
    echo "tick qdepth=$qdepth $(date -u +%H:%M:%SZ)"
    last_qdepth=$qdepth
  fi
  sleep 300
done
