"""Which modules and Gradle tasks a change needs. Pure: file lists and build files in, names out."""
import re

ALWAYS = [
    ":architecture-tests:test",
    ":architecture-tests:architectureTest",
    ":quality:detekt-rules:guardrailDetekt",
    ":quality:detekt-rules:newFileGuardrailDetekt",
    "checkArchitectureBoundaries",
]
EVERY_MODULE_DIRS = ("android-compose/build-logic/", "android-compose/gradle/")
EVERY_MODULE_FILES = {
    "android-compose/build.gradle.kts",
    "android-compose/settings.gradle.kts",
    "android-compose/gradle.properties",
    "android-compose/gradlew",
    "android-compose/gradlew.bat",
}
SLOW_TEST_LIST = "android-compose/slow-tests.txt"
SLOW_TEST_MODULES = {":desktop", ":sharedUI"}


def modules_of(settings):
    return re.findall(r'^include\("(:[\w:-]+)"\)', settings, re.M)


def dependencies(builds):
    return {m: set(re.findall(r'project\(\s*"(:[\w:-]+)"', text)) for m, text in builds.items()}


def closure(graph, mods):
    while True:
        more = {m for m, deps in graph.items() if mods & deps} - mods
        if not more:
            return mods
        mods = mods | more


def touches_every_module(path):
    return path in EVERY_MODULE_FILES or path.startswith(EVERY_MODULE_DIRS)


def changed_modules(paths, modules):
    if any(map(touches_every_module, paths)):
        return set(modules)
    changed = {m for m in modules if any(p.startswith(f"android-compose/{m[1:].replace(':', '/')}/") for p in paths)}
    return changed | SLOW_TEST_MODULES if SLOW_TEST_LIST in paths else changed


def multiplatform_tasks(build):
    jvm = re.search(r"\bjvm\s*[( {]", build) is not None
    compile = ["compileKotlinJvm"] * jvm + ["compileAndroidMain"] * ("com.android.kotlin.multiplatform.library" in build)
    return compile, "jvmTest" if jvm else "testDebugUnitTest"


def compile_and_test(module, build):
    """The compile tasks of a module and the name of its fast test task."""
    if module == ":architecture-tests":
        return [], ""
    if 'org.jetbrains.kotlin.jvm"' in build:
        return ["compileKotlin"], "test"
    if 'org.jetbrains.kotlin.multiplatform"' in build:
        return multiplatform_tasks(build)
    if module == ":app":
        return ["compileRootDebugKotlin", "compileSideloadDebugKotlin"], "testRootDebugUnitTest"
    return ["compileDebugKotlin"] * ("baken.android.library" in build), "testDebugUnitTest"


def module_tasks(module, build, test_classes):
    compile, test = compile_and_test(module, build)
    if not test:
        return []
    if "io.gitlab.arturbosch.detekt" in build:
        compile = compile + ["detekt"]
    tasks = [f"{module}:{t}" for t in compile]
    if compile and test_classes:
        tasks.append(f"{module}:{test}")
        tasks += [part for name in test_classes for part in ("--tests", "*." + name)]
    return tasks


def selected_tests(lines):
    return {module: names for module, *names in (line.split() for line in lines)}


def plan(affected, builds, tests, api_changed):
    tasks = ALWAYS + ["apiCheck"] * api_changed
    for module in affected:
        tasks += module_tasks(module, builds[module], tests.get(module))
    return tasks
