#!/usr/bin/env bash
# Downloads a UI audit capture (manifest.json + png/) from the UI Audit workflow.
#   fetch_capture.sh <run-id>        a specific workflow run
#   fetch_capture.sh pr:<number>     the latest successful run on that pull request's branch
#   fetch_capture.sh                 the latest successful run on main
# Unpacks into scripts/ui-audit/.capture/ (git-ignored) and prints the manifest digest for the review.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out="${here}/.capture"
arg="${1:-}"

if [[ "${arg}" =~ ^[0-9]+$ ]]; then
  run="${arg}"
else
  branch=main
  if [[ "${arg}" == pr:* ]]; then
    branch="$(gh pr view "${arg#pr:}" --json headRefName -q .headRefName)"
  fi
  run="$(gh run list --workflow ui-audit.yml --branch "${branch}" --status success --limit 1 --json databaseId -q '.[0].databaseId')"
fi
[[ -n "${run}" ]] || { echo "no UI Audit run found" >&2; exit 1; }

rm -rf "${out}"
mkdir -p "${out}"
gh run download "${run}" --pattern 'ui-audit-capture-*' --dir "${out}/dl"
shopt -s nullglob
manifests=("${out}"/dl/*/manifest.json)
[[ ${#manifests[@]} -eq 1 ]] || { echo "expected one downloaded capture manifest" >&2; exit 1; }
python3 "${here}/validate_review.py" --capture-root "${out}/dl" --manifest "${manifests[0]}" --digest >/dev/null
src="$(dirname "${manifests[0]}")"
mv "${src}"/* "${out}/"
rm -rf "${out}/dl"
echo "capture from run ${run} in ${out}"
python3 "${here}/validate_review.py" --capture-root "${out}" --manifest "${out}/manifest.json" --digest
