"""Resolve and read records selected by the UI audit workflow."""
import json
from pathlib import Path


def captured_path(path: Path, root: Path) -> Path:
    resolved = path.resolve()
    if not resolved.is_relative_to(root):
        raise ValueError(f"Path is outside {root}: {path}")
    return resolved


def read_manifest(path: Path, capture_root: Path | None) -> dict:
    if capture_root is None:
        return json.loads(path.read_text(encoding="utf-8"))
    capture = captured_path(path.parent, capture_root.resolve())
    manifest_path = captured_path(capture / path.name, capture)
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    check_capture_images(manifest, capture)
    return manifest


def check_capture_images(manifest: dict, capture: Path) -> None:
    images = captured_path(capture / "png", capture)
    for screen in manifest["screens"]:
        check_capture_image(Path(screen["png"]), capture, images)


def check_capture_image(name: Path, capture: Path, images: Path) -> None:
    if name.parts[:1] != ("png",):
        raise ValueError(f"Expected a path relative to the capture's png directory: {name}")
    if name.suffix != ".png":
        raise ValueError(f"Expected a capture PNG: {name}")
    if not captured_path(capture / name, images).is_file():
        raise ValueError(f"Missing capture image: {name}")


def read_review(path: Path, reviews_root: Path | None) -> dict:
    if reviews_root is not None:
        path = captured_path(path, reviews_root.resolve())
    return json.loads(path.read_text(encoding="utf-8"))
