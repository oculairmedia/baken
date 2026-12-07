#!/usr/bin/env python3
"""Require matching generated Kotlin and Cargo graph on every native target."""
import json
from pathlib import Path
import sys

from verify_artifacts import confined


TARGETS = {
    "linux": ({"linux-x86-64"}, "Linux ABI proof missing"),
    "windows": ({"win32-x86-64"}, "Windows ABI proof missing"),
    "android": ({"armeabi-v7a", "arm64-v8a", "x86", "x86_64"}, "Android ABI matrix incomplete"),
}


def read_proof(root: Path, mode: str) -> dict:
    proof = root / mode / "proof.json"
    payload = json.loads(confined(proof, root).read_text(encoding="utf-8"))
    if payload["mode"] != mode:
        raise SystemExit(f"Wrong proof mode: {proof}")
    return payload


def check_parity(proofs: dict) -> None:
    for field in ("generated_kotlin_sha256", "cargo_lock_sha256"):
        values = {mode: proof[field] for mode, proof in proofs.items()}
        if len(set(values.values())) != 1:
            raise SystemExit(f"Native artifact parity failed for {field}: {values}")


def check_abis(proofs: dict) -> None:
    for mode, (abis, message) in TARGETS.items():
        if set(proofs[mode]["natives"]) != abis:
            raise SystemExit(message)


def verify_matrix(root: Path) -> None:
    root = root.resolve()
    proofs = {mode: read_proof(root, mode) for mode in TARGETS}
    check_parity(proofs)
    check_abis(proofs)
    print("Generated Kotlin and Cargo lock match Linux, Windows, and all Android ABIs")


if __name__ == "__main__":
    verify_matrix(Path(sys.argv[1]))
