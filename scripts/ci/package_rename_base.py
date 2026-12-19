"""Read a PR base as if the package rename (letta-mobile-j7trt track C) had already happened there.

The base-comparing gates (baseline-ratchet-guard.py, tree-hygiene.py, changed-kotlin-code.py,
check-api-doc-undocumented.py, tools/structure_report) compare HEAD with the PR base. Across the
package-root rename every moved file would read as new and every baseline line naming a package or
a source path as added. These helpers apply the rename's own deterministic mapping
(scripts/rebrand/rename-packages.py) to base content and paths, so only real changes remain.
On a base that is already renamed both are identities; in a checkout the rename has not reached
(or without the rename script) they do nothing.
"""
from __future__ import annotations

import importlib.util
from functools import lru_cache
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
RENAME_SCRIPT = REPO / "scripts" / "rebrand" / "rename-packages.py"
# The rename has happened in this checkout when sharedLogic's common sources live under the new root.
RENAMED_MARKER = REPO / "android-compose" / "sharedLogic" / "src" / "commonMain" / "kotlin"


@lru_cache(maxsize=1)
def _rename():
    if not RENAME_SCRIPT.is_file():
        return None
    spec = importlib.util.spec_from_file_location("rename_packages", RENAME_SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module if RENAMED_MARKER.joinpath(*module.NEW).is_dir() else None


def base_text(text: str) -> str:
    """Base-revision file content with package references renamed."""
    module = _rename()
    return text if module is None else module.rename_text(text)[0]


def base_path(path: str) -> str:
    """A base-revision repository path with its package directories renamed."""
    module = _rename()
    return path if module is None else module.rename_path(path)
