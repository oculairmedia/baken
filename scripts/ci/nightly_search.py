"""python3 scripts/ci/nightly_search.py GOOD BAD bash /absolute/path/to/reproduce.sh"""

import subprocess as sp
import sys
import tempfile
from pathlib import Path


def search(commits, runner, limit=10):
    """Commits exclude known good and include known bad, oldest first."""
    low, high = -1, len(commits) - 1
    while high - low > 1:
        if not limit:
            raise SystemExit(
                f"Budget exhausted: {commits[low+1]} through {commits[high]}"
            )
        limit -= 1
        mid = (low + high) // 2
        result = runner(commits[mid])
        if result == 0:
            low = mid
        elif result == 1:
            high = mid
        else:
            raise SystemExit("Inconclusive runner; aborting")
    return commits[high]


def main(good, bad, *command):
    chain = sp.check_output(
        ["git", "rev-list", "--first-parent", bad], text=True
    ).splitlines()
    start = chain.index(sp.check_output(["git", "rev-parse", good], text=True).strip())
    if not start or not command:
        raise SystemExit(__doc__)
    with tempfile.TemporaryDirectory() as temp:
        tree = Path(temp) / "test"
        sp.check_call(["git", "worktree", "add", "--detach", tree, good])
        try:

            def run(commit):
                sp.check_call(["git", "switch", "--detach", commit], cwd=tree)
                return sp.run(command, cwd=tree, timeout=1800).returncode

            print(search(chain[:start][::-1], run))
        finally:
            sp.check_call(["git", "worktree", "remove", tree])


if __name__ == "__main__":
    main(*sys.argv[1:])
