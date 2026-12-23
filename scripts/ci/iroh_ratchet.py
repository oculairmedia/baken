"""Pin current Iroh consumers; remove entries as they migrate to Baken."""

import re
import subprocess
import sys
import tomllib
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[2]
BASELINE = Path("scripts/ci/iroh-kotlin-baseline.txt")
CATALOG = "android-compose/gradle/libs.versions.toml"
CARRIER = "core/crates/core-carrier-iroh/Cargo.toml"
WASM = "android-compose/native/iroh-wasm/"  # Temporary independent stack.
PACKAGES = {"iroh", "iroh-mdns-peer-lookup"}
EXPECTED_RUST = {
    ("core/Cargo.toml", "workspace.dependencies", "iroh"): {
        "version": "=1.5.0", "default-features": False,
    },
    ("core/Cargo.toml", "workspace.dependencies", "iroh-mdns-peer-lookup"): "=0.1.2",
    (CARRIER, "dependencies", "iroh"): {"workspace": True, "features": ["tls-ring", "metrics"]},
    (CARRIER, "dependencies", "iroh-mdns-peer-lookup"): {"workspace": True},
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


def rust_dependencies(document):
    overrides = [(f"patch.{registry}", table) for registry, table in document.get("patch", {}).items()]
    overrides.append(("replace", document.get("replace", {})))
    for section, table in overrides:
        for key, spec in table.items():
            package = key.split(":", 1)[0]
            if package in PACKAGES or (isinstance(spec, dict) and spec.get("package") in PACKAGES):
                yield section, key, spec
    tables = [("", document), ("workspace.", document.get("workspace", {}))]
    tables.extend((f"target.{target}.", table) for target, table in document.get("target", {}).items())
    for prefix, table in tables:
        for section in ("dependencies", "dev-dependencies", "build-dependencies",
                        "dev_dependencies", "build_dependencies"):
            for alias, spec in table.get(section, {}).items():
                package = spec.get("package", alias) if isinstance(spec, dict) else alias
                if package in PACKAGES or alias in PACKAGES:
                    yield prefix + section, alias, spec


def inventory(paths, read):
    kotlin, gradle, rust, locks, catalogs, versions = {}, {}, {}, {}, {}, {}
    scanned = dict.fromkeys(("Kotlin", "Gradle", "Cargo manifests", "Cargo locks", "Gradle catalogs"), 0)
    for path in paths:
        name = PurePosixPath(path).name
        if path.endswith(".kt"):
            scanned["Kotlin"] += 1
            if KOTLIN.search(uncomment(read(path))):
                kotlin[kotlin_entry(path)] = True
        elif path.endswith((".gradle", ".gradle.kts")):
            scanned["Gradle"] += 1
            for declaration in GRADLE.findall(uncomment(read(path))):
                key = path, re.sub(r"\s+", "", declaration)
                gradle[key] = gradle.get(key, 0) + 1
        elif name == "Cargo.toml":
            scanned["Cargo manifests"] += 1
            for section, alias, spec in rust_dependencies(tomllib.loads(read(path))):
                rust[path, section, alias] = spec
        elif name == "Cargo.lock":
            scanned["Cargo locks"] += 1
            found = [p["version"] for p in tomllib.loads(read(path)).get("package", []) if p["name"] == "iroh"]
            if found:
                locks[path] = sorted(found)
        elif path.endswith(".versions.toml"):
            scanned["Gradle catalogs"] += 1
            document = tomllib.loads(read(path))
            for alias, spec in document.get("libraries", {}).items():
                coordinate = spec if isinstance(spec, str) else spec.get("module", "")
                if coordinate.startswith("computer.iroh:") or (isinstance(spec, dict) and spec.get("group") == "computer.iroh"):
                    catalogs[path, alias] = spec
            if "iroh" in document.get("versions", {}):
                versions[path] = document["versions"]["iroh"]
    return scanned, (kotlin, gradle, rust, locks, catalogs, versions)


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


def main():
    listed = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=ROOT,
    ).decode("utf-8").split("\0")
    paths = sorted({path for path in listed if path and (ROOT / path).is_file()})

    def read(path):
        return (ROOT / path).read_text(encoding="utf-8")

    baseline = {tuple(line.split(" ", 1)): True for line in read(BASELINE).splitlines()}
    scanned, (kotlin, gradle, _, locks, _, versions), errors = check(paths, read, baseline)
    print("Iroh ratchet scanned: " + ", ".join(f"{n} {kind}" for kind, n in scanned.items()))
    print("Kotlin Iroh consumers: " + ", ".join(
        f"{sum(kind == target for kind, _ in kotlin)} {target}" for target in ("production", "test")
    ))
    for lock, resolved in sorted(locks.items()):
        print(f"Resolved Iroh ({lock}): {', '.join(resolved)}")
    for script, alias in sorted(gradle):
        if alias.startswith("libs.iroh"):
            print(f"Gradle catalog Iroh ({script}, {alias}): {versions.get(CATALOG, 'missing')}")
    for error in errors:
        print(error, file=sys.stderr)
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
