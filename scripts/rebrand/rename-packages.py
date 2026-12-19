#!/usr/bin/env python3
"""Rename the Kotlin/Java package root com.letta.mobile to ca.oculair.baken (letta-mobile-j7trt, track C).

Run from anywhere inside the repository; it works on the whole checkout. Python 3 stdlib only.

    python3 scripts/rebrand/rename-packages.py            # rename in place, then print a summary
    python3 scripts/rebrand/rename-packages.py --check    # exit 1 if any old package reference remains

What it does, deterministically (a second run changes nothing):
1. `git mv` every tracked path that spells the old root: the source directories `.../com/letta/mobile/...`
   of every source set (history follows the files), the Room schema directories named after the
   database class, and the `com.letta.mobile.*.gradle.kts` precompiled plugin. Emptied `com/letta`
   directories are removed.
2. Rewrites every reference in every tracked text file: `package`/`import` lines, fully qualified
   names, Gradle namespaces and plugin ids, manifests, ProGuard/R8 rules, API dumps, detekt and
   architecture baselines, ART profiles (`Lcom/letta/mobile/...;`), JNI symbols
   (`Java_com_letta_mobile_...`), Compose resource accessors (`com_letta_mobile_...`), regex text
   (`com\\.letta\\.mobile`), uniffi.toml and the generated uniffi Kotlin, scripts, workflows and docs.

3. Not done here (it needs a compiler): the JVM API dumps name value-class members by a hash of the
   fully qualified name, so after the rename run `./gradlew apiDump` from android-compose/ and copy
   each `api/linux_x64/{jvm,android}/*.api` over its `api/mingw_x64` mirror
   (scripts/ci/api-dump-mirror-check.sh verifies the mirror).

Left alone, because they are not package references (see `protected`):
- the root-debug application id `com.letta.mobile.dev` (track A owns application ids);
- on-device data paths `/data/user/0/com.letta.mobile/...`, `/data/data/...`, `uninstall com.letta.mobile`
  and the Loki label `app="com.letta.mobile"` (application id / data dirs: tracks A and B);
- A2UI catalog ids `com.letta.mobile:<catalog>/vN`, which agents already send on the wire;
- pinned serial names `@SerialName("com.letta.mobile....")`, under which stored and relayed data
  was written (CanvasAcl, ConversationTarget, MemoryParityItem and AppServerInboundFrame subtypes; a
  sealed subtype without an explicit name is serialized under its class name, so it must be pinned
  before the rename runs);
- binary files (prebuilt .so libraries keep their compiled symbols), captured agent transcripts that
  tests hash or replay verbatim (`VERBATIM`) and this script.

Branch owners (a PR opened before the rename merged): let R be the rename commit on main.
    git fetch origin && git rebase R^          # base the branch on the commit before the rename
    python3 <this script>                     # the same deterministic rename, on your tip
    git add -A && git commit -m "rename packages"
    git reset --soft R && git commit -m "<your change>"   # your diff, now in renamed form, on R
    git rebase origin/main
Because the rename is deterministic, rename(R^ + your change) - rename(R^) is exactly your change.

The base-comparing CI gates load this file (scripts/ci/package_rename_base.py) to read the PR base
in renamed form, so the rename itself is not reported as new baseline lines or new files.
"""
from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

OLD = ("com", "letta", "mobile")
NEW = ("ca", "oculair", "baken")
SELF = "scripts/rebrand/rename-packages.py"
# Captured agent transcripts: recorded text that tests hash or replay byte for byte, not package references.
VERBATIM = frozenset({
    SELF,
    "scripts/rebrand/test_rename_packages.py",
    "android-compose/sharedLogic/src/jvmTest/resources/exact-tool-turns.json",
    "android-compose/sharedLogic/src/jvmTest/resources/appserver/child-tail.jsonl",
})

# Literal separators, longest first: a doubly and a singly escaped dot (regex text inside string
# literals), then dot (names), slash (paths, JVM descriptors) and underscore (JNI, resource accessors).
SEPARATORS = ("\\\\.", "\\.", ".", "/", "_")
REFERENCE = re.compile(
    r"(?:(?<=L)|(?<![A-Za-z0-9]))"
    + OLD[0] + "(?P<sep>" + "|".join(map(re.escape, SEPARATORS)) + ")" + OLD[1] + "(?P=sep)" + OLD[2]
    + r"(?![A-Za-z0-9])"
)
# Path segments as separate string arguments: os.path.join(..., "com", "letta", "mobile", ...).
SEGMENTS = re.compile(r"""(?P<q>["'])""" + OLD[0] + r"(?P=q)(?P<comma>\s*,\s*)(?P=q)" + OLD[1]
                      + r"(?P=q)(?P=comma)(?P=q)" + OLD[2] + r"(?P=q)")

DATA_PATH_PREFIXES = ("/data/user/0/", "/data/data/", "uninstall ")
LOKI_LABEL_PREFIXES = ('app="', 'app=\\"')
SERIAL_NAME = re.compile(r'@SerialName\(\s*"$')
CATALOG_ID = re.compile(r":[a-z][a-z0-9-]*/v\d")
DEV_APP_ID = re.compile(r"dev(?![A-Za-z0-9_])")
BINARY_SUFFIXES = (".so", ".dll", ".dylib", ".jar", ".apk", ".aar", ".png", ".jpg", ".jpeg", ".gif", ".webp",
                   ".ico", ".ttf", ".otf", ".woff", ".woff2", ".zip", ".gz", ".riv", ".onnx", ".bin", ".keystore")


def protected(text: str, match: re.Match) -> bool:
    """True when [match] is an application id, data path, wire id or pinned serial name, not a package."""
    start, end, sep = match.start(), match.end(), match.group("sep")
    before = text[max(0, start - 16):start]
    if before.endswith(DATA_PATH_PREFIXES) or before.endswith(LOKI_LABEL_PREFIXES):
        return True
    if SERIAL_NAME.search(text[max(0, start - 24):start]):
        return True
    if sep == "." and CATALOG_ID.match(text, end):
        return True
    return sep != "/" and sep != "_" and text.startswith(sep, end) and DEV_APP_ID.match(text, end + len(sep)) is not None


def rename_text(text: str) -> tuple[str, int]:
    """[text] with every package reference renamed, and how many references were renamed."""
    count, parts, last = 0, [], 0
    for match in REFERENCE.finditer(text):
        if protected(text, match):
            continue
        parts += [text[last:match.start()], match.group("sep").join(NEW)]
        last = match.end()
        count += 1
    parts.append(text[last:])

    def segments(match: re.Match) -> str:
        quote, comma = match.group("q"), match.group("comma")
        return comma.join(quote + part + quote for part in NEW)

    renamed, segment_count = SEGMENTS.subn(segments, "".join(parts))
    return renamed, count + segment_count


def remaining(text: str) -> list[re.Match]:
    """The package references [rename_text] would still rename."""
    return [m for m in REFERENCE.finditer(text) if not protected(text, m)] + list(SEGMENTS.finditer(text))


def rename_path(path: str) -> str:
    """A repository path with its package directories (`com/letta/mobile`) and dotted names renamed."""
    return rename_text(path)[0]


def git(root: Path, *args: str) -> str:
    return subprocess.run(["git", "-C", str(root), *args], check=True, capture_output=True,
                          text=True, encoding="utf-8").stdout


def tracked_files(root: Path) -> list[str]:
    return [path for path in git(root, "ls-files", "-z").split("\0") if path]


def read_text(path: Path) -> str | None:
    """The file as UTF-8 text, or None for binaries, symlinks and missing files. Line endings are kept."""
    if path.is_symlink() or not path.is_file() or path.name.lower().endswith(BINARY_SUFFIXES):
        return None
    try:
        return path.read_bytes().decode("utf-8")
    except UnicodeDecodeError:
        return None


def moves(paths: list[str]) -> dict[str, str]:
    return {path: rename_path(path) for path in paths if path != SELF and rename_path(path) != path}


def move_files(root: Path, plan: dict[str, str]) -> int:
    """`git mv` each file; files that keep their name are moved in batches per target directory."""
    batches: dict[str, list[str]] = defaultdict(list)
    single: list[tuple[str, str]] = []
    for source, target in sorted(plan.items()):
        if (root / target).exists():
            raise SystemExit(f"rename-packages: {target} already exists; refusing to overwrite it with {source}")
        if os.path.basename(source) == os.path.basename(target):
            batches[os.path.dirname(target)].append(source)
        else:
            single.append((source, target))
    for directory, sources in sorted(batches.items()):
        (root / directory).mkdir(parents=True, exist_ok=True)
        for chunk in range(0, len(sources), 200):
            git(root, "mv", "--", *sources[chunk:chunk + 200], directory + "/")
    for source, target in single:
        (root / target).parent.mkdir(parents=True, exist_ok=True)
        git(root, "mv", "--", source, target)
    return len(plan)


def remove_empty_dirs(root: Path, plan: dict[str, str]) -> None:
    """Remove the directories the moves emptied, deepest first; a directory with untracked files stays."""
    directories = {Path(source).parent for source in plan}
    candidates = {parent for directory in directories for parent in [directory, *directory.parents]}
    for directory in sorted(candidates, key=lambda item: len(item.parts), reverse=True):
        full = root / directory
        if directory.parts and full.is_dir() and not any(full.iterdir()):
            full.rmdir()


def rewrite_files(root: Path, paths: list[str]) -> tuple[int, int]:
    files = references = 0
    for path in paths:
        if path in VERBATIM:
            continue
        text = read_text(root / path)
        if text is None:
            continue
        renamed, count = rename_text(text)
        if count and renamed != text:
            (root / path).write_bytes(renamed.encode("utf-8"))
            files += 1
            references += count
    return files, references


def check(root: Path) -> int:
    paths = tracked_files(root)
    stale_paths = sorted(moves(paths))
    hits: list[str] = []
    for path in paths:
        if path in VERBATIM:
            continue
        text = read_text(root / path)
        for match in remaining(text) if text else ():
            line = text.count("\n", 0, match.start()) + 1
            hits.append(f"{path}:{line}: {text.splitlines()[line - 1].strip()[:160]}")
    for path in stale_paths[:20]:
        print(f"path: {path}")
    for hit in hits[:50]:
        print(hit)
    if stale_paths or hits:
        print(f"rename-packages --check: FAIL: {len(stale_paths)} path(s) and {len(hits)} reference(s) still name "
              f"{'.'.join(OLD)}; run python3 {SELF}", file=sys.stderr)
        return 1
    print(f"rename-packages --check: OK: no {'.'.join(OLD)} package reference in {len(paths)} tracked files")
    return 0


def rename(root: Path) -> int:
    plan = moves(tracked_files(root))
    moved = move_files(root, plan)
    remove_empty_dirs(root, plan)
    rewritten, references = rewrite_files(root, tracked_files(root))
    print(f"rename-packages: {'.'.join(OLD)} -> {'.'.join(NEW)}")
    print(f"  files moved:        {moved}")
    print(f"  files rewritten:    {rewritten}")
    print(f"  references changed: {references}")
    if moved or rewritten:
        print("  next: ./gradlew apiDump (android-compose/), mirror linux_x64 JVM dumps to mingw_x64, then commit")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--check", action="store_true", help="only report; exit 1 if any old package reference remains")
    args = parser.parse_args(argv)
    root = Path(subprocess.run(["git", "rev-parse", "--show-toplevel"], check=True, capture_output=True,
                               text=True).stdout.strip())
    return check(root) if args.check else rename(root)


if __name__ == "__main__":
    sys.exit(main())
