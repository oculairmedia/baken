"""prove [base]: rules, compile and matching tests for the commit, and a proof of it. prove --check <sha> [file] verifies one."""
import json
import os
import re
import subprocess as sp
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import prove_plan
from prove_build import TIMED_OUT, run_build

HERE = Path(__file__).resolve().parent
ROOT = Path("android-compose")
NOT_COVERED = "Rust, workflow execution, packaging, web/native, device, screenshots and unselected tests"


def git(*args):
    return sp.check_output(["git", *args], text=True).strip()


def folder(module):
    return ROOT / module[1:].replace(":", "/")


def plan(base):
    paths = git("diff", "--no-renames", "--name-only", base, "HEAD").splitlines()
    modules = prove_plan.modules_of((ROOT / "settings.gradle.kts").read_text("utf8"))
    builds = {m: (folder(m) / "build.gradle.kts").read_text("utf8") for m in modules}
    changed = prove_plan.changed_modules(paths, modules)
    affected = sorted(prove_plan.closure(prove_plan.dependencies(builds), changed))
    lines = sp.check_output([sys.executable, HERE / "affected_tests.py", ".", "HEAD", "150", base], text=True).splitlines()
    api_changed = any((folder(m) / "api").exists() for m in changed)
    return affected, prove_plan.plan(affected, builds, prove_plan.selected_tests(lines), api_changed)


def valid(data, sha):
    """Whether [data] is a green proof for exactly [sha]."""
    if not isinstance(data, dict):
        return False
    tasks, tests = data.get("tasks"), data.get("tests")
    right_commit = data.get("commit") == sha and re.fullmatch("[0-9a-f]{40}", str(data.get("base"))) is not None
    ran = isinstance(tasks, list) and set(prove_plan.ALWAYS) <= set(tasks)
    return right_commit and ran and data.get("green") is True and type(tests) is int and tests > 0


def check(sha, file):
    lines = re.findall(r"^BAKEN-PROOF (.+)$", file.read_text("utf8"), re.M)
    return len(lines) == 1 and valid(json.loads(lines[0]), sha)


def count_tests(tasks):
    reports = (folder(t.rsplit(":", 1)[0]) / "build/test-results" / t.rsplit(":", 1)[1] for t in tasks if t.startswith(":"))
    return sum(int(ET.parse(xml).getroot().get("tests")) for report in reports for xml in report.glob("TEST-*.xml"))


def outcome(data):
    if data["timed_out"]:
        return "BUILD TIMEOUT (900s limit)"
    return f"{'PASS' if data['green'] else 'FAIL'}, {data['tests']} tests"


def block(data):
    tasks = " ".join(t for t in data["tasks"] if not t.startswith(("*", "--")))
    return (
        f"Proof {data['commit'][:10]} vs {data['base'][:10]}: {outcome(data)}, "
        f"{data['seconds']}s (waited {data['waited']}s, built {data['built']}s)\n"
        f"Modules: {', '.join(data['modules'])}\nTasks: {tasks}\nNOT covered: {data['excluded']}\n"
        f"<!--\nBAKEN-PROOF {json.dumps(data)}\n-->\n"
    )


def unchanged(sha):
    return not git("status", "--porcelain") and git("rev-parse", "HEAD") == sha


def prove(base, file):
    if git("status", "--porcelain"):
        sys.exit("Commit changes first")
    start = time.monotonic()
    sha = git("rev-parse", "HEAD")
    mods, tasks = plan(base)
    print(mods, tasks, flush=True)
    rules = sp.run(["bash", HERE / "fast-rules.sh"], env=dict(os.environ, BASE=base)).returncode
    print("rules and selection seconds", round(time.monotonic() - start), flush=True)
    rc, waited, built = run_build(tasks, ROOT)
    tests = 0 if rc == TIMED_OUT else count_tests(tasks)
    data = dict(
        commit=sha, base=base, modules=mods, tasks=tasks, tests=tests, waited=waited, built=built,
        timed_out=rc == TIMED_OUT, seconds=round(time.monotonic() - start),
        green=rc == 0 and rules == 0 and tests > 0 and unchanged(sha), excluded=NOT_COVERED,
    )
    file.write_text(block(data), "utf8")
    print(block(data), file)
    return data["green"]


def main(args):
    os.chdir(git("rev-parse", "--show-toplevel"))
    file = Path(git("rev-parse", "--git-path", "proof.md"))
    if args[:1] == ["--check"]:
        return check(args[1], Path(args[2]) if len(args) > 2 else file)
    return prove(git("merge-base", "HEAD", *(args[:1] or ["origin/main"])), file)


if __name__ == "__main__":
    sys.exit(not main(sys.argv[1:]))
