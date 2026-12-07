"""Confine capture-derived references to an operator-selected directory."""
from contextlib import contextmanager
from pathlib import Path
from tempfile import NamedTemporaryFile


def descendant(root: Path, *parts: str) -> Path:
    """Resolve one descendant and follow only links that remain inside the root."""
    for part in parts:
        if part in ("", ".", "..") or "/" in part or "\\" in part or ":" in part:
            raise ValueError("invalid capture path component")
    path = root.joinpath(*parts).resolve()
    if not path.is_relative_to(root):
        raise ValueError("capture path escapes its selected directory")
    return path


@contextmanager
def run_output(root: Path, name: str):
    """Replace a flat run artifact without writing through an existing filesystem link."""
    path = descendant(root, name)
    if (root / name).is_symlink():
        raise ValueError("run output cannot be a symbolic link")
    with NamedTemporaryFile(dir=root, delete=False) as file:
        temporary = Path(file.name)
    try:
        yield temporary
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)
