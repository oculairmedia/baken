#!/usr/bin/env python3
"""Exercise the actual inline workflow step with a mocked GitHub API."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/pr-body-policy.yml").read_text()
STEP = textwrap.dedent(WORKFLOW.split("        run: |\n", 1)[1])
CONTEXT = "b" * 40 + ":" + "c" * 40
BODY = "Edited prose\nShared implementation searched: a/b"
ENV = dict(PR_NUMBER="1", GITHUB_REPOSITORY="owner/repo", HEAD_SHA="head",
           POLICY_CONTEXT=CONTEXT, POLICY_RESULT="success",
           POLICY_BODY_HASH=hashlib.sha256(BODY.encode()).hexdigest())
MOCK = r'''#!/usr/bin/env python3
import json, os, sys
args = sys.argv[1:]
assert args.pop(0) == "api", args
path = args[-1] if "--jq" not in args else args[args.index("--jq") - 1]
if path.endswith("/rerun"):
    assert args[:2] == ["-X", "POST"], args
    print("POST " + path)
elif path.endswith("/logs"):
    assert "--allow-escape-sequences" in args
    if os.environ.get("LOG_ERROR"):
        sys.exit(1)
    print(os.environ["GATE_LOG"])
elif "/pulls/" in path:
    if "--jq" in args:
        print("head")
    else:
        print(json.dumps({"head": {"sha": os.environ.get("LIVE_HEAD", "head")},
                          "body": os.environ["LIVE_BODY"]}))
elif "/workflows/android.yml/runs?" in path:
    print(123)
elif path.endswith("/runs/123"):
    print("completed")
elif path.endswith("/jobs?per_page=100"):
    print(os.environ["JOBS"])
else:
    raise AssertionError(args)
'''


def check(mock, jobs, expected_post, **overrides):
    env = {**os.environ, **ENV, "PATH": f"{mock}:{os.environ['PATH']}",
           "JOBS": json.dumps(jobs), "LIVE_BODY": BODY,
           "GATE_LOG": f"2026-12-06T18:22:04.9444307Z PR_BODY_POLICY_CONTEXT_V1={CONTEXT}",
           **overrides}
    result = subprocess.run(["bash", "-c", STEP], env=env, check=True,
                            capture_output=True, text=True)
    assert ("POST " in result.stdout) == expected_post, (overrides, result.stdout)


with tempfile.TemporaryDirectory() as tmp:
    gh = Path(tmp, "gh")
    gh.write_text(MOCK)
    gh.chmod(0o755)
    green = {"jobs": [{"id": 1, "name": "pr-body-gate", "conclusion": "success"},
                      {"id": 2, "name": "test", "conclusion": "success"}]}
    check(tmp, green, False)
    check(tmp, green, True, POLICY_RESULT="failure")
    check(tmp, green, True, LIVE_BODY="Body changed after the fast check")
    check(tmp, green, True, POLICY_CONTEXT="d" * 40 + ":" + "c" * 40)
    check(tmp, green, True, GATE_LOG="legacy job, no context marker")
    check(tmp, green, True, LOG_ERROR="1")
    check(tmp, green, False, LIVE_HEAD="new-head")
    for job in green["jobs"]:
        job["conclusion"] = "failure"
        check(tmp, green, True)
        job["conclusion"] = "success"
    print("9 refresh cases passed")
    # Optional replay of the six bot-triggered attempts: use the prior attempt's actual
    # job set and synthesize only the context marker/current successful policy snapshot.
    if len(sys.argv) > 1:
        for run, attempt in [(47676387209, 1), (47676542914, 1), (47677592884, 1),
                             (47677592884, 2), (47682632625, 1), (47685370054, 1)]:
            jobs = json.loads(Path(sys.argv[1], f"{run}_attempts_{attempt}").read_text())
            check(tmp, jobs, False)
            check(tmp, jobs, True, GATE_LOG="legacy job, no context marker")
        print("6 observed job sets replayed (matching context and legacy fallback)")
