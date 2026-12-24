"""Count raw id parameters and id literals per file, as IdRatchetScan.kt does, without Gradle.

The architecture test (TypedIdRepositoryArchitectureTest) stays the authority. This copy runs in
the pre-push hook, so a new `fooId: String` fails in a second instead of after a CI run.
"""

import re
import sys
from pathlib import Path

COMPOSE = Path(__file__).resolve().parents[2] / "android-compose"
NAME = r"[a-z]\w*(?:Id|ID)\s*:\s*String\b\s*\??(?![\w.<])"
PARAMETER = re.compile(r"\b" + NAME)
PROPERTY = re.compile(
    r"\b(?:val|var)\s+(?:<[^;\n]*>\s*)?(?:[A-Za-z_]\w*(?:\s*<[^;\n]*>)?\s*\??\s*\.\s*)*" + NAME
)
PREFIX = re.compile(r'"(?:conv-default-|client-|cm-|agent-(?=["$]))')
DEFAULT = re.compile(r'"default"')
CONTEXT = re.compile(
    r"\bid\b|[a-z0-9]Ids?\b|\bID\b|_ID\b|[Cc]onversation|CONVERSATION|\bconv\b|[a-z]Conv\b"
)
SKIPPED = ("/build/", "/generated/", "/ksp/")
LITERAL_EXEMPT = {
    "core/ids", "core/testutil", "architecture-tests", "baselineprofile", "build-logic", "drawbox",
    "macrobenchmark", "plugin-api-testkit", "quality/detekt-rules", "sharedUI-devfixtures",
}


def raw_id_parameters(line):
    """Parameters typed String; property declarations do not count."""
    properties = [match.span() for match in PROPERTY.finditer(line)]
    return sum(
        not any(start <= match.start() and match.end() <= end for start, end in properties)
        for match in PARAMETER.finditer(line)
    )


def id_literals(line):
    defaults = len(DEFAULT.findall(line)) if CONTEXT.search(line) else 0
    return len(PREFIX.findall(line)) + defaults


def modules(compose):
    folders = [f for f in compose.iterdir() if f.is_dir()]
    folders += [f for top in list(folders) for f in top.iterdir() if f.is_dir()]
    named = ((f.relative_to(compose).as_posix(), f) for f in folders)
    return {name: f for name, f in named if (f / "src").is_dir() and (f / "build.gradle.kts").is_file()}


def production_files(compose, module):
    source_sets = [s for s in (module / "src").iterdir() if s.is_dir() and "test" not in s.name.lower()]
    files = [(f.relative_to(compose).as_posix(), f) for s in source_sets for f in s.rglob("*.kt")]
    return [(path, f) for path, f in files if not any(part in f"/{path}/" for part in SKIPPED)]


def count_file(file, counter):
    lines = file.read_text(encoding="utf-8").splitlines()
    return sum(counter(line) for line in lines if not line.lstrip().startswith(("//", "*", "/*")))


def counts(compose, wanted, counter):
    found = {
        path: count_file(file, counter)
        for name, module in modules(compose).items() if wanted(name)
        for path, file in production_files(compose, module)
    }
    return {path: number for path, number in found.items() if number}


def baseline(file):
    rows = (line.split() for line in file.read_text(encoding="utf-8").splitlines())
    return {row[0]: int(row[1]) for row in rows if row and not row[0].startswith("#")}


def typed_id_module(name):
    return name != "core/testutil" and (name in {"sharedLogic", "sharedUI"} or name.startswith("core/"))


def problems(compose):
    tests = compose / "architecture-tests"
    parameters = counts(compose, typed_id_module, raw_id_parameters)
    allowed = baseline(tests / "raw-id-params-baseline.txt")
    report = [
        f"{path}: {number} String id parameters, {allowed.get(path, 0)} allowed; use the typed id"
        for path, number in sorted(parameters.items()) if number > allowed.get(path, 0)
    ]
    literals = counts(compose, lambda name: name not in LITERAL_EXEMPT, id_literals)
    known = baseline(tests / "id-literal-baseline.txt")
    for path in sorted(literals.keys() | known.keys()):
        number, limit = literals.get(path, 0), known.get(path, 0)
        if number != limit:
            hint = "use IdFormats" if number > limit else "lower its id-literal-baseline.txt line"
            report.append(f"{path}: {number} id literals, baseline {limit}; {hint}")
    return report


def main():
    report = problems(COMPOSE)
    print("\n".join(report) or "id ratchets: OK")
    return 1 if report else 0


if __name__ == "__main__":
    sys.exit(main())
