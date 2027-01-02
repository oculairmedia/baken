#!/usr/bin/env python3
"""Tests a change can affect: affected_tests.py <worktree> commit budget base

Follows real references (same package or import) from the changed Kotlin files. Takes the tests that use them directly and
widens step by step while the list stays within the budget (default 150 classes). Project-wide rules (architecture, guards,
ratchets) are never in the list: always run them as well.
"""
import collections, re, subprocess, sys, threading

G = sys.argv[1]
REV = sys.argv[2] if len(sys.argv) > 2 else "HEAD"
BUDGET = int(sys.argv[3]) if len(sys.argv) > 3 else 150


def git(*a):
    return subprocess.run(
        ["git", "-C", G, *a],
        check=True,
        capture_output=True,
        text=True,
        errors="replace",
    ).stdout


decl = re.compile(
    r"^(?:@\S+\s+)*(?:(?:public|internal|private|abstract|open|sealed|data|value|enum|annotation|inline|suspend|expect|actual|tailrec|operator|infix|const|lateinit|fun)\s+)*(?:class|interface|object|typealias|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, *]+\.)?`?(\w+)",
    re.M,
)
word = re.compile(r"\b[A-Za-z_]\w+\b")
cache = {}


def parse(blob, text):
    if blob in cache:
        return cache[blob]
    pkg = (re.search(r"^package\s+([\w.]+)", text, re.M) or [None, ""])[1]
    imp = set(re.findall(r"^import\s+([\w.*]+)", text, re.M))
    body = re.sub(r"^(import|package).*$", "", text, flags=re.M)
    names = {n for n in decl.findall(body)}
    r = cache[blob] = (pkg, imp, names, set(word.findall(body)))
    return r


sha = git("rev-parse", REV).strip()
base = git("merge-base", sha, sys.argv[4]).strip()
changed = [
    f
    for f in git("diff", "--name-only", "--diff-filter=ACMR", base, sha).split("\n")
    if f.endswith(".kt")
]
ls = [
    l.split(None, 3) for l in git("ls-tree", "-r", sha).split("\n") if l.endswith(".kt")
]
F = {x[3]: x[2] for x in ls if "/src/" in x[3]}
miss = [b for b in F.values() if b not in cache]
if miss:
    p = subprocess.Popen(
        ["git", "-C", G, "cat-file", "--batch"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
    )
    threading.Thread(
        target=lambda: (
            p.stdin.write(("\n".join(miss) + "\n").encode()),
            p.stdin.close(),
        )
    ).start()
    for b in miss:
        h = p.stdout.readline().split()
        d = p.stdout.read(int(h[2]))
        p.stdout.read(1)
        parse(b, d.decode("utf8", "replace"))
    p.wait()
P = {f: cache[b] for f, b in F.items()}
byname = collections.defaultdict(list)
for f, (pkg, _, names, _) in P.items():
    for n in names:
        byname[n].append((pkg, f))
rev = collections.defaultdict(set)
for f, (pkg, imp, _, used) in P.items():
    for n in used:
        for q, g in byname.get(n, ()):
            if (
                g != f
                and len(byname[n]) < 200
                and (q == pkg or f"{q}.{n}" in imp or f"{q}.*" in imp)
            ):
                rev[g].add(f)
isT = lambda f: re.search(r"/src/\w*[tT]est\w*/", f) is not None
cls = lambda f: f.split("/")[-1][:-3]
allT = {cls(f) for f in P if isT(f) and re.search(r"Tests?$", cls(f))}
dist = {f: 0 for f in changed if f in P}
fr = set(dist)
L = []
for d in range(0, 5):
    L.append({cls(f) for f in dist if isT(f) and cls(f) in allT})
    nx = {g for f in fr for g in rev[f] if g not in dist}
    for g in nx:
        dist[g] = d + 1
    fr = nx

step = min(1, len(L) - 1)
while step + 1 < len(L) and len(L[step + 1]) <= BUDGET:
    step += 1
where = {}
for f in dist:
    if isT(f) and cls(f) in L[step]:
        where[cls(f)] = (
            re.sub(r"^android-compose/", "", f).split("/src/")[0].replace("/", ":")
        )
mods = collections.defaultdict(list)
for c, m in sorted(where.items()):
    mods[m].append(c)
print(
    f"changed {len(changed)} files, {len(L[step])} of {len(allT)} test classes within {step} steps (per step {[len(x) for x in L]})",
    file=sys.stderr,
)
for m, cs in sorted(mods.items()):
    print(f":{m}", " ".join(cs))
