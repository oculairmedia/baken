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


def stage(native: Path, output: Path, release_tag: str) -> dict[str, str]:
    version = release_tag.removeprefix("v")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\+[A-Za-z0-9.-]+)?", version):
        raise ValueError(f"invalid desktop release version: {release_tag!r}")

    assets = sorted(path for path in native.iterdir() if path.is_file())
    exe = [path for path in assets if path.suffix.lower() == ".exe" and not path.stem.lower().endswith("-jvm")]
    msi = [path for path in assets if path.suffix.lower() == ".msi" and not path.stem.lower().endswith("-jvm")]
    if not exe or not msi:
        raise ValueError("expected the native NSIS and MSI installers")
    maps = [path.with_name(path.name + ".blockmap") for path in exe]
    for sidecar in maps:
        if not sidecar.is_file() or sidecar.stat().st_size == 0:
            raise ValueError(f"missing or empty NSIS blockmap: {sidecar.name}")

    appimage = native / f"baken-{release_tag}-linux-x64.AppImage"
    if not appimage.is_file():
        raise ValueError(f"missing native AppImage: {appimage.name}")
    deb = [path for path in assets if path.suffix == ".deb"]
    if len(deb) > 1:
        raise ValueError("expected at most one optional native DEB")
    deb_asset = deb[0].as_posix() if deb else ""
    if "\n" in deb_asset or "\r" in deb_asset:
        raise ValueError("invalid native DEB path")

    for platform, files in (("Windows", exe + msi + maps), ("Linux", [appimage] + deb)):
        platform_dir = output / f"release-assets-{platform}"
        platform_dir.mkdir(parents=True)
        for path in files:
            shutil.copyfile(path, platform_dir / path.name)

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
