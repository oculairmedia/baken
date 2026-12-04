#!/usr/bin/env bash
# Runs one UI audit review with a headless Claude agent:
#   run_review.sh [<run-id> | pr:<number>]
# Fetches the capture (fetch_capture.sh), hands the agent review_prompt.txt plus the capture's
# location, then validates the review it writes. Needs `gh` and the `claude` CLI on PATH; the agent
# needs the Mobbin tools for its citations.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
bash "${here}/fetch_capture.sh" "${1:-}"
digest="$(python3 "${here}/validate_review.py" --manifest "${here}/.capture/manifest.json" --digest)"
review="${here}/reviews/$(date +%F).json"

claude -p "$(cat "${here}/review_prompt.txt")

The capture is unpacked in ${here}/.capture (manifest.json and png/). Its manifestDigest is ${digest}.
Write the review to ${review}." --permission-mode acceptEdits

python3 "${here}/validate_review.py" --manifest "${here}/.capture/manifest.json" "${review}"
