#!/usr/bin/env python3
"""Stage only native update assets for Nucleus's per-platform manifest generator."""

import argparse
from pathlib import Path
import re
import shutil


def channel_for(version: str) -> str:
    _, separator, prerelease = version.split("+", 1)[0].partition("-")
    if not separator or not prerelease:
        return "latest"
    return "alpha" if re.match(r"alpha(?:[^a-z]|$)", prerelease.lower()) else "beta"


def windows_installers(assets: list[Path], extension: str) -> list[Path]:
    return [path for path in assets if path.suffix.lower() == extension and not path.stem.lower().endswith("-jvm")]


def required_blockmap(installer: Path) -> Path:
    sidecar = installer.with_name(installer.name + ".blockmap")
    if not sidecar.is_file() or sidecar.stat().st_size == 0:
        raise ValueError(f"missing or empty NSIS blockmap: {sidecar.name}")
    return sidecar


def windows_assets(assets: list[Path]) -> list[Path]:
    exe = windows_installers(assets, ".exe")
    msi = windows_installers(assets, ".msi")
    if not exe or not msi:
        raise ValueError("expected the native NSIS and MSI installers")
    return exe + msi + [required_blockmap(path) for path in exe]


def linux_assets(native: Path, assets: list[Path], release_tag: str) -> tuple[list[Path], str]:
    appimage = native / f"baken-{release_tag}-linux-x64.AppImage"
    if not appimage.is_file():
        raise ValueError(f"missing native AppImage: {appimage.name}")
    deb = [path for path in assets if path.suffix == ".deb"]
    if len(deb) > 1:
        raise ValueError("expected at most one optional native DEB")
    deb_asset = deb[0].as_posix() if deb else ""
    if "\n" in deb_asset or "\r" in deb_asset:
        raise ValueError("invalid native DEB path")
    return [appimage] + deb, deb_asset


def copy_assets(files: list[Path], destination: Path) -> None:
    destination.mkdir(parents=True)
    for path in files:
        shutil.copyfile(path, destination / path.name)


def stage(native: Path, output: Path, release_tag: str) -> dict[str, str]:
    version = release_tag.removeprefix("v")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\+[A-Za-z0-9.-]+)?", version):
        raise ValueError(f"invalid desktop release version: {release_tag!r}")

    assets = sorted(path for path in native.iterdir() if path.is_file())
    windows = windows_assets(assets)
    linux, deb_asset = linux_assets(native, assets, release_tag)
    copy_assets(windows, output / "release-assets-Windows")
    copy_assets(linux, output / "release-assets-Linux")
    return {"version": version, "channel": channel_for(version), "deb_asset": deb_asset}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("native", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("release_tag")
    args = parser.parse_args()
    for key, value in stage(args.native, args.output, args.release_tag).items():
        print(f"{key}={value}")


if __name__ == "__main__":
    main()
