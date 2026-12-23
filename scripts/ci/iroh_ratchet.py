"""Pin current Iroh consumers; remove entries as they migrate to Baken."""

import re
import subprocess
import sys
import tomllib
from collections import Counter
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[2]
BASELINE = Path("scripts/ci/iroh-kotlin-baseline.txt")
CATALOG = "android-compose/gradle/libs.versions.toml"
CARRIER = "core/crates/core-carrier-iroh/Cargo.toml"
WASM = "android-compose/native/iroh-wasm/"  # Temporary independent stack.
PACKAGES = {"iroh", "iroh-mdns-peer-lookup", "iroh-relay"}
NATIVE = 'target.cfg(not(all(target_family = "wasm", target_os = "unknown")))'
EXPECTED_RUST = {
    ("core/Cargo.toml", "workspace.dependencies", "iroh"): {
        "version": "=1.5.0", "default-features": False,
    },
    ("core/Cargo.toml", "workspace.dependencies", "iroh-mdns-peer-lookup"): "=0.1.2",
    ("core/Cargo.toml", "workspace.dependencies", "iroh-relay"): {
        "version": "=1.5.0", "default-features": False,
    },
    (CARRIER, "dependencies", "iroh"): {"workspace": True, "features": ["tls-ring", "metrics"]},
    (CARRIER, NATIVE + ".dependencies", "iroh-mdns-peer-lookup"): {"workspace": True},
    # Test only: the loopback relay for the browser proof.
    (CARRIER, NATIVE + ".dev-dependencies", "iroh-relay"): {
        "workspace": True, "features": ["server", "tls-ring"],
    },
    (WASM + "Cargo.toml", "dependencies", "iroh"): {
        "version": "1.0.0", "default-features": False, "features": ["tls-ring"],
    },
}
EXPECTED_LOCKS = {"core/Cargo.lock": ["1.5.0"], WASM + "Cargo.lock": ["1.0.3"]}
EXPECTED_GRADLE = {
    (f"android-compose/{module}/build.gradle.kts", alias): 1
    for module, alias in [
        ("cli", "libs.iroh"), ("desktop", "libs.iroh"),
        ("iroh-wrapper-cli", "libs.iroh"), ("sharedLogic", "libs.iroh"),
        ("sharedLogic", "libs.iroh.android"),
    ]
}
EXPECTED_CATALOG = {
    (CATALOG, alias): {"module": f"computer.iroh:{alias}", "version": {"ref": "iroh"}}
    for alias in ("iroh", "iroh-android")
}

# Keep string literals: reflective class names and native binding metadata also
# couple a file to Iroh. Strip only comments, including nested Kotlin blocks.
TOKENS = re.compile(r'""".*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*|\*/', re.S)
KOTLIN = re.compile(r"(?<![\w.])`?computer`?\s*\.\s*`?iroh`?(?![\w-])(?=\s*\.|[\"`])")
GRADLE = re.compile(
    r"\blibs\s*\.\s*iroh(?:\s*\.\s*android)?\b|\bcomputer\.iroh:"
    r"|\bgroup\s*[:=]\s*['\"]computer\.iroh['\"]"
    r"|\bfindLibrary\s*\(\s*['\"]iroh(?:-android)?['\"]"
)


def uncomment(text):
    end = depth = 0
    result = []
    while match := TOKENS.search(text, end):
        token = match[0]
        result.append(text[end:match.start()])
        end = match.end()
        if token == "/*":
            depth = 1
            while depth and (boundary := re.search(r"/\*|\*/", text[end:])):
                depth += 1 if boundary[0] == "/*" else -1
                end += boundary.end()
            if depth:
                return "".join(result)
            result.append(" ")
        elif not token.startswith("//"):
            result.append(token)
    return "".join(result) + text[end:]


def kotlin_entry(path):
    parts = PurePosixPath(path).parts
    source_set = parts[parts.index("src") + 1] if "src" in parts[:-1] else ""
    return ("test" if "test" in source_set.lower() else "production", path)


def package_name(alias, spec):
    return spec.get("package", alias) if isinstance(spec, dict) else alias


def rust_overrides(document):
    for registry, table in document.get("patch", {}).items():
        yield from override_entries(f"patch.{registry}", table)
    yield from override_entries("replace", document.get("replace", {}))


def override_entries(section, table):
    for key, spec in table.items():
        package = key.split(":", 1)[0]
        if package in PACKAGES or package_name(package, spec) in PACKAGES:
            yield section, key, spec


def dependency_tables(document):
    yield "", document
    yield "workspace.", document.get("workspace", {})
    for target, table in document.get("target", {}).items():
        yield f"target.{target}.", table


def dependency_entries(prefix, table):
    sections = ("dependencies", "dev-dependencies", "build-dependencies",
                "dev_dependencies", "build_dependencies")
    for section in sections:
        yield from iroh_dependencies(prefix + section, table.get(section, {}))


def iroh_dependencies(section, dependencies):
    for alias, spec in dependencies.items():
        if package_name(alias, spec) in PACKAGES or alias in PACKAGES:
            yield section, alias, spec


def rust_dependencies(document):
    yield from rust_overrides(document)
    for prefix, table in dependency_tables(document):
        yield from dependency_entries(prefix, table)


def scan_kotlin(path, text, entries):
    if KOTLIN.search(uncomment(text)):
        entries[kotlin_entry(path)] = True


def scan_gradle(path, text, entries):
    entries.update((path, re.sub(r"\s+", "", match)) for match in GRADLE.findall(uncomment(text)))


def scan_manifest(path, text, entries):
    for section, alias, spec in rust_dependencies(tomllib.loads(text)):
        entries[path, section, alias] = spec


def scan_lock(path, text, entries):
    packages = tomllib.loads(text).get("package", [])
    versions = sorted(package["version"] for package in packages if package["name"] == "iroh")
    if versions:
        entries[path] = versions


def is_iroh_library(spec):
    if isinstance(spec, str):
        return spec.startswith("computer.iroh:")
    return spec.get("module", "").startswith("computer.iroh:") or spec.get("group") == "computer.iroh"


def scan_catalog(path, text, entries):
    libraries, versions = entries
    document = tomllib.loads(text)
    libraries.update(((path, alias), spec) for alias, spec in document.get("libraries", {}).items()
                     if is_iroh_library(spec))
    if "iroh" in document.get("versions", {}):
        versions[path] = document["versions"]["iroh"]


def scan_file(path, read, scanners, scanned):
    for matches, label, scan, entries in scanners:
        if matches(path):
            scanned[label] += 1
            scan(path, read(path), entries)
            return


def inventory(paths, read):
    kotlin, gradle, rust, locks, catalogs, versions = {}, Counter(), {}, {}, {}, {}
    scanners = (
        (lambda path: path.endswith(".kt"), "Kotlin", scan_kotlin, kotlin),
        (lambda path: path.endswith((".gradle", ".gradle.kts")), "Gradle", scan_gradle, gradle),
        (lambda path: PurePosixPath(path).name == "Cargo.toml", "Cargo manifests", scan_manifest, rust),
        (lambda path: PurePosixPath(path).name == "Cargo.lock", "Cargo locks", scan_lock, locks),
        (lambda path: path.endswith(".versions.toml"), "Gradle catalogs", scan_catalog, (catalogs, versions)),
    )
    scanned = dict.fromkeys((label for _, label, _, _ in scanners), 0)
    for path in paths:
        scan_file(path, read, scanners, scanned)
    return scanned, (kotlin, dict(gradle), rust, locks, catalogs, versions)


def differences(label, actual, expected):
    for key in sorted(actual.keys() - expected.keys()):
        yield f"{label}: new entry {key} = {actual[key]}"
    for key in sorted(expected.keys() - actual.keys()):
        yield f"{label}: stale entry {key}; lower the baseline"
    for key in sorted(actual.keys() & expected.keys()):
        if actual[key] != expected[key]:
            yield f"{label}: {key}: expected {expected[key]}, found {actual[key]}"


def check(paths, read, baseline):
    scanned, actual = inventory(paths, read)
    expected = (baseline, EXPECTED_GRADLE, EXPECTED_RUST, EXPECTED_LOCKS,
                EXPECTED_CATALOG, {CATALOG: "1.2.0"})
    labels = ("Kotlin consumer", "Gradle dependency", "Rust dependency", "Cargo resolution",
              "Gradle catalog", "Gradle version")
    errors = [f"{label}: scanned zero files" for label, count in scanned.items() if not count]
    for label, found, allowed in zip(labels, actual, expected):
        errors.extend(differences(label, found, allowed))
    return scanned, actual, errors


def repo_paths():
    listed = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=ROOT,
    ).decode("utf-8").split("\0")
    return sorted({path for path in filter(None, listed) if (ROOT / path).is_file()})


def read_repo_file(path):
    return (ROOT / path).read_text(encoding="utf-8")


def report(scanned, actual, errors):
    kotlin, gradle, _, locks, _, versions = actual
    print("Iroh ratchet scanned: " + ", ".join(f"{n} {kind}" for kind, n in scanned.items()))
    consumers = Counter(kind for kind, _ in kotlin)
    print(f"Kotlin Iroh consumers: {consumers['production']} production, {consumers['test']} test")
    for lock, resolved in sorted(locks.items()):
        print(f"Resolved Iroh ({lock}): {', '.join(resolved)}")
    aliases = ((script, alias) for script, alias in sorted(gradle) if alias.startswith("libs.iroh"))
    for script, alias in aliases:
        print(f"Gradle catalog Iroh ({script}, {alias}): {versions.get(CATALOG, 'missing')}")
    for error in errors:
        print(error, file=sys.stderr)


def main():
    paths = repo_paths()
    baseline = {tuple(line.split(" ", 1)): True for line in read_repo_file(BASELINE).splitlines()}
    scanned, actual, errors = check(paths, read_repo_file, baseline)
    report(scanned, actual, errors)
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
