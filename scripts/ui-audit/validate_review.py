#!/usr/bin/env python3
"""Validate a UI audit review against review.schema.json and the capture manifest.

The schema covers shape; this adds what a schema cannot express:
  * every manifest screen has exactly one verdict, and no verdict names an unknown screen;
  * redundancy "found" is backed by a remove/consolidate finding that lists the screen;
  * a "none" justification quotes the screen's own action labels;
  * every target is a real label or text of the screens its finding lists, and every listed
    screen contains at least one target (no finding claims screens it does not touch);
  * before and after differ and "after" carries no hedging words;
  * the review was made from this manifest (digest) and topFindings point at real findings.

Usage:
  validate_review.py --manifest manifest.json review.json [review2.json ...]
  validate_review.py --manifest manifest.json --digest
Exit 0 when every review passes, 1 otherwise (each problem printed on its own line).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

import jsonschema

SCHEMA_PATH = Path(__file__).with_name("review.schema.json")
CUTS = {"remove", "consolidate"}
# Words that make an "after" a wish rather than a change.
HEDGES = re.compile(
    r"\b(consider|maybe|perhaps|possibly|might|could|should probably|revisit|rethink|explore|tbd|"
    r"somehow|improve|better|cleaner|nicer|tweak|polish|etc)\b",
    re.IGNORECASE,
)
MIN_QUOTED_LABELS = 2


def manifest_digest(manifest: dict) -> str:
    ids = sorted(screen["id"] for screen in manifest["screens"])
    return hashlib.sha256("\n".join(ids).encode()).hexdigest()


def _norm(text: str) -> str:
    return " ".join(text.lower().split())


def _vocabulary(record: dict) -> list[str]:
    return [_norm(a["label"]) for a in record.get("actions", [])] + [_norm(t["text"]) for t in record.get("texts", [])]


def _matches(target: str, vocabulary: list[str]) -> bool:
    needle = _norm(target)
    return any(needle == item or needle in item for item in vocabulary)


def validate(review: dict, manifest: dict) -> list[str]:
    errors: list[str] = []
    schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    validator = jsonschema.Draft202012Validator(schema)
    for error in sorted(validator.iter_errors(review), key=lambda e: list(e.absolute_path)):
        where = "/".join(str(p) for p in error.absolute_path) or "(root)"
        errors.append(f"schema: {where}: {error.message}")
    if errors:
        return errors

    records = {screen["id"]: screen for screen in manifest["screens"]}

    if review["manifestDigest"] != manifest_digest(manifest):
        errors.append("manifestDigest does not match this manifest: the review was made from another capture")

    verdicts: dict[str, dict] = {}
    for verdict in review["screens"]:
        sid = verdict["screen"]
        if sid in verdicts:
            errors.append(f"{sid}: reviewed twice")
        verdicts[sid] = verdict
        if sid not in records:
            errors.append(f"{sid}: not in the manifest")
    for sid in sorted(set(records) - set(verdicts)):
        errors.append(f"{sid}: skipped (no verdict)")

    findings: dict[str, dict] = {}
    cut_screens: set[str] = set()
    for finding in review["findings"]:
        fid = finding["id"]
        if fid in findings:
            errors.append(f"{fid}: duplicate finding id")
        findings[fid] = finding
        listed = [s for s in finding["screens"] if s in records]
        for sid in finding["screens"]:
            if sid not in records:
                errors.append(f"{fid}: lists unknown screen {sid}")
        vocab = {sid: _vocabulary(records[sid]) for sid in listed}
        for target in finding["targets"]:
            if not any(_matches(target, v) for v in vocab.values()):
                errors.append(f"{fid}: target {target!r} is not a label or text of any screen it lists")
        for sid in listed:
            if not any(_matches(t, vocab[sid]) for t in finding["targets"]):
                errors.append(f"{fid}: lists {sid} but none of its targets appear there")
        if _norm(finding["before"]) == _norm(finding["after"]):
            errors.append(f"{fid}: before and after are the same")
        hedge = HEDGES.search(finding["after"])
        if hedge:
            errors.append(f"{fid}: after is vague ({hedge.group(0)!r}); state the concrete change")
        if finding["change"] in CUTS:
            if finding["kind"] != "redundancy":
                errors.append(f"{fid}: a {finding['change']} finding must be kind redundancy")
            cut_screens.update(listed)

    for sid, verdict in verdicts.items():
        if sid not in records:
            continue
        if verdict["redundancy"] == "found" and sid not in cut_screens:
            errors.append(f"{sid}: redundancy found but no remove/consolidate finding lists it")
        if verdict["redundancy"] == "none":
            if sid in cut_screens:
                errors.append(f"{sid}: redundancy none, yet a remove/consolidate finding lists it")
            labels = {_norm(a["label"]) for a in records[sid].get("actions", [])}
            text = _norm(verdict.get("justification", ""))
            quoted = {label for label in labels if label and label in text}
            needed = min(MIN_QUOTED_LABELS, len(labels))
            if len(quoted) < needed:
                errors.append(
                    f"{sid}: justification quotes {len(quoted)} of the screen's action labels; needs {needed}"
                )

    for fid in review["topFindings"]:
        if fid not in findings:
            errors.append(f"topFindings: unknown finding {fid}")
    return errors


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
        name = Path(screen["png"])
        if name.is_absolute() or name.parts[:1] != ("png",) or name.suffix != ".png":
            raise ValueError(f"Expected a capture-relative PNG: {name}")
        if not captured_path(capture / name, images).is_file():
            raise ValueError(f"Missing capture image: {name}")


def read_review(path: Path, reviews_root: Path | None) -> dict:
    if reviews_root is not None:
        path = captured_path(path, reviews_root.resolve())
    return json.loads(path.read_text(encoding="utf-8"))


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--digest", action="store_true", help="print the manifest digest and exit")
    parser.add_argument("reviews", nargs="*", type=Path)
    parser.add_argument("--capture-root", type=Path, help="confine an extracted manifest and its PNGs")
    parser.add_argument("--reviews-root", type=Path, help="confine reviews selected by an automated caller")
    args = parser.parse_args(argv)
    if not args.digest and not args.reviews:
        parser.error("give at least one review")
    return args


def main(argv: list[str]) -> int:
    args = parse_args(argv)
    try:
        return check(args)
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(error, file=sys.stderr)
        return 1


def check(args: argparse.Namespace) -> int:
    manifest = read_manifest(args.manifest, args.capture_root)
    if args.digest:
        print(manifest_digest(manifest))
        return 0
    failed = False
    for path in args.reviews:
        errors = validate(read_review(path, args.reviews_root), manifest)
        if errors:
            failed = True
            print(f"{path}: {len(errors)} problem(s)")
            for error in errors:
                print(f"  {error}")
        else:
            print(f"{path}: ok")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
