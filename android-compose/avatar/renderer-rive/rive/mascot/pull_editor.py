"""Pull the artist's editor changes back toward the generator.

The generator (gen_scene.py) is the source of truth; the editor is where the art director
retimes and reshapes. This tool shows exactly what the editor changed so those changes can be
ported into gen_scene.py (or, for a one-off, into scene.rml) instead of being lost on the next
regenerate.

    python pull_editor.py <mascot.rev | pulled-project-dir> [--write-report report.md]

Steps it takes:
  1. a .rev is converted with `rive create <tmp> --from-rev=<file.rev>` (the CLI's importer);
     a directory is used as-is (already converted);
  2. both scene.rml files are parsed, push-assigned ids stripped, and every <LinearAnimation>,
     <StateMachine> layer, and the artboard's node tree compared by NAME;
  3. the report lists animations added / removed / changed (with the keyed properties whose
     keyframes differ), machine layers whose transitions differ, and nodes whose attributes
     differ - enough to open gen_scene.py at the right function.

The .rev export and the report destination must lie inside the working directory or this
script's directory.

Export the .rev from the editor: File > Export > Download .rev (or the Revisions panel).
"""
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from contextlib import contextmanager, nullcontext
from pathlib import Path

from rivecli import rive_bin, same_file

HERE = os.path.dirname(os.path.abspath(__file__))
ID_ATTR = re.compile(r'\s+id="\d+:\d+"')
UNNAMED_CONTAINERS = ("LinearAnimation", "StateMachine", "StateMachineLayer", "KeyedObject", "KeyedProperty")


def checked_argument(value):
    """A command-line path that cannot be read as an option or smuggle a NUL byte."""
    if not value:
        raise ValueError("Expected a file or directory path, got an empty argument")
    if value.startswith("-"):
        raise ValueError(f"Expected a file or directory path, not an option: {value!r}")
    if chr(0) in value:
        raise ValueError(f"Expected a file or directory path without NUL bytes: {value!r}")
    return value


def allowed_roots():
    """Directories the tool may read revisions from and write reports into."""
    return (Path.cwd().resolve(), Path(HERE).resolve())


def confined(resolved):
    """`resolved` itself, provided it lies inside one of the allowed roots."""
    for root in allowed_roots():
        if resolved.is_relative_to(root):
            return resolved
    raise ValueError(f"Path must be inside the working directory or {HERE}: {resolved}")


def revision_file(rev_path):
    """The resolved, existing `.rev` export inside an allowed root, as a plain string."""
    resolved = confined(Path(rev_path).resolve(strict=True))
    if not resolved.is_file():
        raise ValueError(f"Expected a revision file: {resolved}")
    if resolved.suffix.lower() != ".rev":
        raise ValueError(f"Expected a .rev export: {resolved}")
    return str(resolved)


@contextmanager
def converted_project(rev_path):
    revision = revision_file(rev_path)
    with tempfile.TemporaryDirectory(prefix="mascot-pull-") as parent:
        # Rive creates the project directory. Retain its private parent until comparison ends.
        project = Path(parent) / "project"
        command = [rive_bin(), "create", str(project), f"--from-rev={revision}"]
        subprocess.run(command, shell=False, check=True)
        yield project


def load(path):
    with open(path, encoding="utf-8") as f:
        return ET.fromstring(ID_ATTR.sub("", f.read()))


def norm(el):
    """A canonical string for an element subtree, ids already stripped, attribute order fixed."""
    attrs = " ".join(f'{k}="{v}"' for k, v in sorted(el.attrib.items()))
    inner = "".join(norm(c) for c in el)
    return f"<{el.tag} {attrs}>{inner}</{el.tag}>"


def animations(root):
    return {a.get("name"): a for a in root.iter("LinearAnimation")}


def layers(root):
    return {l.get("name"): l for l in root.iter("StateMachineLayer")}


def named_nodes(root):
    out = {}
    for el in root.iter():
        name = el.get("name")
        if name and el.tag not in UNNAMED_CONTAINERS:
            out.setdefault(f"{el.tag}:{name}", el)
    return out


def keyed_table(anim):
    """{(objectId, propertyKey): canonical keyframes} for one animation."""
    return {(ko.get("objectId"), kp.get("propertyKey")): norm(kp)
            for ko in anim.iter("KeyedObject") for kp in ko.iter("KeyedProperty")}


def presence(key, ours, theirs):
    """'added' | 'removed' | 'changed' for a key present on at least one side."""
    if key not in ours:
        return "added"
    return "removed" if key not in theirs else "changed"


def keyed_diff(ours, theirs):
    """Which (objectId, propertyKey) keyframe lists differ inside two animations."""
    a, b = keyed_table(ours), keyed_table(theirs)
    head = [f"    {attr}: {ours.get(attr)} -> {theirs.get(attr)}"
            for attr in ("duration", "loopValue", "fps") if ours.get(attr) != theirs.get(attr)]
    lines = [f"    object {key[0]} property {key[1]}: {presence(key, a, b)}"
             for key in sorted(set(a) | set(b)) if a.get(key) != b.get(key)]
    return head + lines


def attribute_changes(ours, theirs):
    """' (k: a -> b, ...)' for the attributes that differ, or ' (children)' when only children do."""
    attrs = [f"{k}: {ours.get(k)} -> {theirs.get(k)}"
             for k in sorted(set(ours.attrib) | set(theirs.attrib)) if ours.get(k) != theirs.get(k)]
    return " (" + ", ".join(attrs) + ")" if attrs else " (children)"


def section(title, ours, theirs, detail):
    """One report section: every name on either side that was added, removed or changed.
    `detail(ours_el, theirs_el)` returns (suffix on the CHANGED line, extra lines under it)."""
    out = [title]
    for name in sorted(set(ours) | set(theirs)):
        if name not in ours:
            out.append(f"- ADDED   {name}")
        elif name not in theirs:
            out.append(f"- REMOVED {name}")
        elif norm(ours[name]) != norm(theirs[name]):
            suffix, extra = detail(ours[name], theirs[name])
            out.append(f"- CHANGED {name}{suffix}")
            out.extend(extra)
    return out


def report(ours_path, theirs_path):
    ours, theirs = load(ours_path), load(theirs_path)
    out = ["# Editor pull report", "", f"ours:   {ours_path}", f"theirs: {theirs_path}", ""]
    out += section("## Animations", animations(ours), animations(theirs),
                   lambda o, t: ("", keyed_diff(o, t)))
    out.append("")
    out += section("## State machine layers", layers(ours), layers(theirs), lambda o, t: ("", []))
    out.append("")
    out += section("## Named nodes (attributes / children)", named_nodes(ours), named_nodes(theirs),
                   lambda o, t: (attribute_changes(o, t), []))
    return "\n".join(out) + "\n"


def project_scene(project_dir):
    """The scene belongs to the selected or converted project directory."""
    root = Path(project_dir).resolve()
    path = root / "scene.rml"
    resolved = path.resolve()
    if not resolved.is_relative_to(root) or not resolved.is_file():
        raise ValueError(f"Expected a project scene within {root}: {path}")
    return resolved


def report_path(path):
    """The report destination with its directory resolved and confined to an allowed root.

    Only the parent is resolved: the final entry may be a link, and it is replaced, never followed."""
    if Path(path).name in ("", ".", ".."):
        raise ValueError(f"Expected a report file name: {path}")
    return confined(Path(path).parent.resolve(strict=True) / Path(path).name)


def write_report(path, text, inputs):
    path = report_path(path)
    if any(same_file(path, source) for source in inputs):
        raise ValueError(f"Report would overwrite an input: {path}")

    # Replace the directory entry so an existing symlink or hard link is never opened for writing.
    stream = tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n", delete=False,
                                         prefix=".pull-report-", dir=path.parent)
    temporary = Path(stream.name)
    try:
        with stream:
            stream.write(text)
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def compare_project(src, destination):
    ours = Path(HERE) / "scene.rml"
    project = converted_project(src) if src.lower().endswith(".rev") else nullcontext(src)
    with project as theirs_dir:
        theirs = project_scene(theirs_dir)
        text = report(ours, theirs)
        if destination is not None:
            write_report(destination, text, (ours, theirs, src))
    return text


def report_destination(argv):
    """The `--write-report` path, or None when the flag is absent."""
    if "--write-report" not in argv:
        return None
    flag = argv.index("--write-report")
    if flag + 1 >= len(argv):
        raise ValueError("--write-report needs a path")
    return Path(checked_argument(argv[flag + 1]))


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    try:
        source = checked_argument(argv[1])
        destination = report_destination(argv)
        text = compare_project(source, destination)
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        return 2
    print(text)
    if destination is not None:
        print(f"wrote {destination}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
