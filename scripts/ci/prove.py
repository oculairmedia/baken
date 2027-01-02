import json, os, re, sys, subprocess as sp, time, xml.etree.ElementTree as ET
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = Path("android-compose")
ALWAYS = [
    ":architecture-tests:test",
    ":architecture-tests:architectureTest",
    ":quality:detekt-rules:guardrailDetekt",
    ":quality:detekt-rules:newFileGuardrailDetekt",
    "checkArchitectureBoundaries",
]


def git(*args):
    return sp.check_output(["git", *args], text=True).strip()


def closure(graph, mods):
    while True:
        more = {m for m, deps in graph.items() if mods & deps} - mods
        if not more:
            return mods
        mods |= more


def plan(base):
    paths = git("diff", "--no-renames", "--name-only", base, "HEAD").splitlines()
    modules = re.findall(
        r'^include\("(:[\w:-]+)"\)',
        (ROOT / "settings.gradle.kts").read_text("utf8"),
        re.M,
    )
    dirs = {m: ROOT / m[1:].replace(":", "/") for m in modules}
    builds = {m: (d / "build.gradle.kts").read_text("utf8") for m, d in dirs.items()}
    graph = {
        m: set(re.findall(r'project\(\s*"(:[\w:-]+)"', s)) for m, s in builds.items()
    }
    changed = {
        m
        for m, d in dirs.items()
        if any(p.startswith(d.as_posix() + "/") for p in paths)
    }
    if any(
        p.startswith(("android-compose/build-logic/", "android-compose/gradle/"))
        or p in {
            "android-compose/build.gradle.kts",
            "android-compose/settings.gradle.kts",
            "android-compose/gradle.properties",
            "android-compose/gradlew",
            "android-compose/gradlew.bat",
        }
        for p in paths
    ):
        changed = set(modules)
    if "android-compose/slow-tests.txt" in paths:
        changed.update({":desktop", ":sharedUI"})
    tasks = ALWAYS.copy()
    if any((dirs[m] / "api").exists() for m in changed):
        tasks.append("apiCheck")
    selected = {}
    for line in sp.check_output(
        [sys.executable, HERE / "affected_tests.py", ".", "HEAD", "150", base],
        text=True,
    ).splitlines():
        m, *names = line.split()
        selected[m] = names
    affected = sorted(closure(graph, changed))
    for m in affected:
        s = builds[m]
        tests = "testDebugUnitTest"
        compile = []
        if m == ":architecture-tests":
            continue
        if 'org.jetbrains.kotlin.jvm"' in s:
            compile = ["compileKotlin"]
            tests = "test"
        elif 'org.jetbrains.kotlin.multiplatform"' in s:
            if re.search(r"\bjvm\s*[( {]", s):
                compile.append("compileKotlinJvm")
                tests = "jvmTest"
            if "com.android.kotlin.multiplatform.library" in s:
                compile.append("compileAndroidMain")
        elif m == ":app":
            compile = ["compileRootDebugKotlin", "compileSideloadDebugKotlin"]
            tests = "testRootDebugUnitTest"
        elif "baken.android.library" in s:
            compile = ["compileDebugKotlin"]
        if "io.gitlab.arturbosch.detekt" in s:
            compile.append("detekt")
        tasks.extend(m + ":" + t for t in compile)
        if compile and selected.get(m):
            tasks.append(m + ":" + tests)
            for name in selected[m]:
                tasks.extend(["--tests", "*." + name])
    return affected, tasks


def valid(data, sha):
    return (
        isinstance(data, dict)
        and data.get("commit") == sha
        and data.get("green") is True
        and isinstance(data.get("tasks"), list)
        and all(t in data["tasks"] for t in ALWAYS)
        and type(data.get("tests")) is int
        and data["tests"] > 0
        and bool(re.fullmatch("[0-9a-f]{40}", str(data.get("base"))))
    )


def main():
    os.chdir(git("rev-parse", "--show-toplevel"))
    file = Path(git("rev-parse", "--git-path", "proof.md"))
    if sys.argv[1:2] == ["--check"]:
        body = (Path(sys.argv[3]) if len(sys.argv) > 3 else file).read_text("utf8")
        lines = re.findall(r"^BAKEN-PROOF (.+)$", body, re.M)
        return not (len(lines) == 1 and valid(json.loads(lines[0]), sys.argv[2]))
    if git("status", "--porcelain"):
        sys.exit("Commit changes first")
    start = time.monotonic()
    sha = git("rev-parse", "HEAD")
    base = git(
        "merge-base", "HEAD", sys.argv[1] if len(sys.argv) > 1 else "origin/main"
    )
    mods, tasks = plan(base)
    print(mods, tasks, flush=True)
    rules = sp.run(
        ["bash", HERE / "fast-rules.sh"], env=dict(os.environ, BASE=base)
    ).returncode
    print("rules and selection seconds", round(time.monotonic() - start), flush=True)
    rc = sp.run(
        [
            "bash",
            "-c",
            'timeout 900 gradle-slot ./gradlew -Parchitecture.strict=true "$@"',
            "prove",
            *tasks,
        ],
        cwd=ROOT,
    ).returncode
    count = 0
    for t in tasks:
        if t.startswith(":"):
            m, task = t[1:].rsplit(":", 1)
            for xml in (ROOT / m.replace(":", "/") / "build/test-results" / task).glob(
                "TEST-*.xml"
            ):
                count += int(ET.parse(xml).getroot().get("tests"))
    data = dict(
        commit=sha,
        base=base,
        modules=mods,
        tasks=tasks,
        tests=count,
        seconds=round(time.monotonic() - start),
        green=not (
            rc
            or rules
            or not count
            or git("status", "--porcelain")
            or git("rev-parse", "HEAD") != sha
        ),
        excluded="Rust, workflow execution, packaging, web/native, device, screenshots and unselected tests",
    )
    block = f"Proof {sha[:10]} vs {base[:10]}: {'PASS' if data['green'] else 'FAIL'}, {count} tests, {data['seconds']}s\nModules: {', '.join(mods)}\nTasks: {' '.join(t for t in tasks if not t.startswith(('*','--')))}\nNOT covered: {data['excluded']}\n<!--\nBAKEN-PROOF {json.dumps(data)}\n-->\n"
    file.write_text(block, "utf8")
    print(block, file)
    return not data["green"]


if __name__ == "__main__":
    sys.exit(main())
