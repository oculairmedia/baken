"""Confine capture-derived references to an operator-selected directory."""
from contextlib import contextmanager
from pathlib import Path, PureWindowsPath
import os
import re
from tempfile import NamedTemporaryFile


INVALID_COMPONENT = re.compile(r"[/\\:]")


def descendant(root: Path, *parts: str) -> Path:
    """Resolve one descendant and follow only links that remain inside the root."""
    for part in parts:
        if part in ("", ".", "..") or INVALID_COMPONENT.search(part):
            raise ValueError("invalid capture path component")
    return resolve_inside(root, root.joinpath(*parts))


def media_path(root: Path, relative: str) -> Path:
    """History may refer to a WAV in any subdirectory of the input root."""
    path = Path(relative)
    if path.is_absolute() or PureWindowsPath(relative).anchor:
        raise ValueError("history WAV path must be relative to the input directory")
    return resolve_inside(root, root / path)


def resolve_inside(root: Path, path: Path) -> Path:
    path = path.resolve()
    if not path.is_relative_to(root):
        raise ValueError("capture path escapes its selected directory")
    return path


def run_output(root: Path, name: str):
    """Replace a flat run artifact without writing through an existing filesystem link."""
    path = descendant(root, name)
    if (root / name).is_symlink():
        raise ValueError("run output cannot be a symbolic link")
    return atomic_output(path)


def checked_output(path: Path) -> Path:
    """A normalized file destination whose directory already exists."""
    normalized = Path(os.path.abspath(path))
    if chr(0) in str(normalized):
        raise ValueError("output path cannot contain a NUL byte")
    if not is_file_destination(normalized):
        raise ValueError("output must be a file in an existing directory")
    return normalized


def is_file_destination(path: Path) -> bool:
    """The path is not a directory itself, and its parent directory exists."""
    if path.is_dir():
        return False
    return path.parent.is_dir()


@contextmanager
def atomic_output(path: Path):
    """Commit a completed output beside its destination without following the final component."""
    path = checked_output(path)
    with NamedTemporaryFile(dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
    try:
        yield temporary
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)
