#!/usr/bin/env bash
# Runs one UI audit review with a headless Claude agent:
#   run_review.sh [<run-id> | pr:<number>]
# Fetches the capture (fetch_capture.sh), hands the agent review_prompt.txt plus the capture's
# location, then validates the review it writes. Needs `gh` and the `claude` CLI on PATH; the agent
# needs the Mobbin tools for its citations.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
bash "${here}/fetch_capture.sh" "${1:-}"
capture="${here}/.capture"
validator=(python3 "${here}/validate_review.py" --capture-root "${capture}" --manifest "${capture}/manifest.json")
digest="$("${validator[@]}" --digest)"
review="${here}/reviews/$(date +%F).json"
[[ ! -L "${here}/reviews" && ! -L "${review}" ]] || { echo "review output is a symbolic link" >&2; exit 1; }

prompt="$(cat "${here}/review_prompt.txt")"
claude -p "${prompt}

The capture is unpacked in ${capture}. Its manifestDigest is ${digest}.
Open only the PNGs listed in the validated manifest. Write the review to ${review}." --permission-mode acceptEdits

"${validator[@]}" --reviews-root "${here}/reviews" -- "${review}"
