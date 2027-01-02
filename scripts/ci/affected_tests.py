#!/usr/bin/env python3
"""Tests a change can affect: affected_tests.py <worktree> commit budget base

Follows real references (same package or import) from the changed Kotlin files. Takes the tests that use them directly and
widens step by step while the list stays within the budget (default 150 classes). Project-wide rules (architecture, guards,
ratchets) are never in the list: always run them as well.
"""
import collections
import re
import subprocess
import sys
import threading

DECLARATION = re.compile(
    r"^(?:@\S+\s+)*(?:(?:public|internal|private|abstract|open|sealed|data|value|enum|annotation|inline|suspend|expect|actual|tailrec|operator|infix|const|lateinit|fun)\s+)*(?:class|interface|object|typealias|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, *]+\.)?`?(\w+)",
    re.M,
)
WORD = re.compile(r"\b[A-Za-z_]\w+\b")
TEST_SOURCE = re.compile(r"/src/\w*[tT]est\w*/")
TEST_CLASS = re.compile(r"Tests?$")
MAX_STEPS = 5
COMMON_NAME = 200  # a name declared this often says nothing about a reference

Parsed = collections.namedtuple("Parsed", "package imports names words")


def parse(text):
    package = (re.search(r"^package\s+([\w.]+)", text, re.M) or [None, ""])[1]
    imports = set(re.findall(r"^import\s+([\w.*]+)", text, re.M))
    body = re.sub(r"^(import|package).*$", "", text, flags=re.M)
    return Parsed(package, imports, set(DECLARATION.findall(body)), set(WORD.findall(body)))


def is_test(path):
    return TEST_SOURCE.search(path) is not None


def class_of(path):
    return path.split("/")[-1][:-3]


def module_of(path):
    return re.sub(r"^android-compose/", "", path).split("/src/")[0].replace("/", ":")


def declarations(files):
    by_name = collections.defaultdict(list)
    for path, parsed in files.items():
        for name in parsed.names:
            by_name[name].append((parsed.package, path))
    return {name: places for name, places in by_name.items() if len(places) < COMMON_NAME}


def sees(user, package, name):
    return package == user.package or f"{package}.{name}" in user.imports or f"{package}.*" in user.imports


def referenced(path, parsed, by_name):
    """The files that declare something [path] refers to."""
    places = ((name, package, source) for name in parsed.words & by_name.keys() for package, source in by_name[name])
    return {source for name, package, source in places if source != path and sees(parsed, package, name)}


def users_of(files):
    """For each file the files that refer to something it declares."""
    by_name = declarations(files)
    users = collections.defaultdict(set)
    for path, parsed in files.items():
        for source in referenced(path, parsed, by_name):
            users[source].add(path)
    return users


def test_classes(paths):
    return {class_of(p) for p in paths if is_test(p) and TEST_CLASS.search(class_of(p))}


def widen(changed, users):
    """Reached files after 0, 1, 2, ... steps along references."""
    reached = set(changed)
    front = set(changed)
    steps = []
    for _ in range(MAX_STEPS):
        steps.append(set(reached))
        front = {user for path in front for user in users[path]} - reached
        reached |= front
    return steps, reached


def choose_step(per_step, budget):
    step = 1
    while step + 1 < len(per_step) and len(per_step[step + 1]) <= budget:
        step += 1
    return step


def by_module(paths, chosen):
    where = {class_of(p): module_of(p) for p in paths if is_test(p) and class_of(p) in chosen}
    modules = collections.defaultdict(list)
    for name, module in sorted(where.items()):
        modules[module].append(name)
    return dict(sorted(modules.items()))


def select(files, changed, budget):
    known = [c for c in changed if c in files]
    steps, reached = widen(known, users_of(files))
    per_step = [test_classes(s) for s in steps]
    step = choose_step(per_step, budget)
    return by_module(reached, per_step[step]), step, [len(s) for s in per_step]


class Repository:
    def __init__(self, root):
        self.root = root

    def git(self, *args):
        command = ["git", "-C", self.root, *args]
        return subprocess.run(command, check=True, capture_output=True, text=True, errors="replace").stdout

    def changed(self, base, sha):
        names = self.git("diff", "--name-only", "--diff-filter=ACMR", base, sha).split("\n")
        return [name for name in names if name.endswith(".kt")]

    def sources(self, sha):
        rows = [line.split(None, 3) for line in self.git("ls-tree", "-r", sha).split("\n") if line.endswith(".kt")]
        blobs = {row[3]: row[2] for row in rows if "/src/" in row[3]}
        texts = self.read(sorted(set(blobs.values())))
        parsed = {blob: parse(text) for blob, text in texts.items()}
        return {path: parsed[blob] for path, blob in blobs.items()}

    def read(self, blobs):
        command = ["git", "-C", self.root, "cat-file", "--batch"]
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as process:
            writer = threading.Thread(target=self.ask, args=(process, blobs))
            writer.start()
            texts = {blob: self.answer(process) for blob in blobs}
            writer.join()
        return texts

    @staticmethod
    def ask(process, blobs):
        process.stdin.write("".join(blob + "\n" for blob in blobs).encode())
        process.stdin.close()

    @staticmethod
    def answer(process):
        size = int(process.stdout.readline().split()[2])
        text = process.stdout.read(size).decode("utf8", "replace")
        process.stdout.read(1)
        return text


def main(root, revision="HEAD", budget="150", base="origin/main"):
    repository = Repository(root)
    sha = repository.git("rev-parse", revision).strip()
    changed = repository.changed(repository.git("merge-base", sha, base).strip(), sha)
    files = repository.sources(sha)
    modules, step, per_step = select(files, changed, int(budget))
    chosen, known = sum(map(len, modules.values())), len(test_classes(files))
    print(f"changed {len(changed)} files, {chosen} of {known} test classes within {step} steps (per step {per_step})", file=sys.stderr)
    for module, names in modules.items():
        print(f":{module}", " ".join(names))


if __name__ == "__main__":
    main(*sys.argv[1:])
