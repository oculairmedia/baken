"""Tests for validate_review.py: a passing review, and one failure per rule of the contract."""
from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from capture_paths import read_manifest, read_review  # noqa: E402
from validate_review import manifest_digest, validate  # noqa: E402

REF = {"url": "https://mobbin.com/screens/abc", "app": "Linear", "pattern": "One New button in the sidebar header"}


def manifest() -> dict:
    def screen(sid: str, labels: list[str], texts: list[str]) -> dict:
        route, rest = sid.split("/")
        state, viewport = rest.split("@")
        return {
            "id": sid, "route": route, "state": state, "viewport": viewport, "png": f"png/{sid}.png",
            "actions": [{"label": label, "role": "Button"} for label in labels],
            "texts": [{"text": text, "heading": False} for text in texts],
        }

    return {
        "schemaVersion": 1,
        "screens": [
            screen("home/loaded@W360", ["New chat", "New conversation", "Settings"], ["Home"]),
            screen("home/loaded@W1200", ["New chat", "New conversation", "Settings"], ["Home"]),
            screen("runs/loaded@W360", ["Refresh", "Filter runs"], ["Runs"]),
        ],
    }


def good_review() -> dict:
    m = manifest()
    return {
        "schemaVersion": 1,
        "manifestCommit": "abcdef1",
        "manifestDigest": manifest_digest(m),
        "reviewer": "test",
        "screens": [
            {"screen": "home/loaded@W360", "redundancy": "found"},
            {"screen": "home/loaded@W1200", "redundancy": "found"},
            {
                "screen": "runs/loaded@W360",
                "redundancy": "none",
                "justification": "Refresh is the only way to pull runs on demand and Filter runs narrows a list "
                "that grows past one screen; neither repeats anything else on the page or in the rail.",
            },
        ],
        "findings": [
            {
                "id": "F-home-new",
                "kind": "redundancy",
                "change": "consolidate",
                "severity": "high",
                "screens": ["home/loaded@W360", "home/loaded@W1200"],
                "targets": ["New chat", "New conversation"],
                "problem": "Two buttons start the same new conversation from the same page header.",
                "before": "Header shows New chat and New conversation side by side at every width.",
                "after": "Header keeps one New chat button; New conversation is deleted.",
                "references": [REF],
            },
        ],
        "topFindings": ["F-home-new"],
    }


class CapturedPathsTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_capture_reads_only_manifest_and_images_inside_the_artifact(self) -> None:
        capture = self.root / "capture"
        capture.mkdir()
        capture_manifest = capture / "manifest.json"
        data = manifest()
        capture_manifest.write_text(json.dumps(data), encoding="utf-8")
        for screen in data["screens"]:
            png = capture / screen["png"]
            png.parent.mkdir(parents=True, exist_ok=True)
            png.write_bytes(b"image fixture")
        self.assertEqual(read_manifest(capture_manifest, capture), data)

        outside = self.root / "sidecar.json"
        outside.write_text(json.dumps(data), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "outside"):
            read_manifest(outside, capture)

        png = capture / data["screens"][0]["png"]
        png.unlink()
        try:
            png.symlink_to(outside)
        except (OSError, NotImplementedError) as error:
            self.skipTest(f"symlinks unavailable: {error}")
        with self.assertRaisesRegex(ValueError, "outside"):
            read_manifest(capture_manifest, capture)

    def test_explicit_manifest_can_be_digested_without_image_files(self) -> None:
        standalone = self.root / "standalone.json"
        data = manifest()
        standalone.write_text(json.dumps(data), encoding="utf-8")
        self.assertEqual(read_manifest(standalone, None), data)
        with self.assertRaisesRegex(ValueError, "Missing capture image"):
            read_manifest(standalone, self.root)

    def test_explicit_files_reject_leaf_links_outside_their_parent(self) -> None:
        selected = self.root / "chosen"
        selected.mkdir()
        outside = self.root / "elsewhere.json"
        outside.write_text("{}", encoding="utf-8")
        alias = selected / "chosen.json"
        try:
            alias.symlink_to(outside)
        except (OSError, NotImplementedError) as error:
            self.skipTest(f"symlinks unavailable: {error}")
        for reader in (read_manifest, read_review):
            with self.subTest(reader=reader.__name__):
                with self.assertRaisesRegex(ValueError, "outside"):
                    reader(alias, None)

    def test_explicit_review_is_allowed_and_automated_reviews_stay_inside_their_root(self) -> None:
        reviews = self.root / "reviews"
        reviews.mkdir()
        outside = self.root / "explicit-review.json"
        outside.write_text("{}", encoding="utf-8")
        self.assertEqual(read_review(outside, None), {})
        selected = reviews / "selected.json"
        try:
            selected.symlink_to(outside)
        except (OSError, NotImplementedError) as error:
            self.skipTest(f"symlinks unavailable: {error}")
        with self.assertRaisesRegex(ValueError, "outside"):
            read_review(selected, reviews)


class ValidateReviewTest(unittest.TestCase):
    def errors(self, review: dict) -> list[str]:
        return validate(review, manifest())

    def assert_error(self, review: dict, fragment: str) -> None:
        errors = self.errors(review)
        self.assertTrue(any(fragment in e for e in errors), f"expected {fragment!r} in {errors}")

    def test_good_review_passes(self) -> None:
        self.assertEqual([], self.errors(good_review()))

    def test_skipped_screen_fails(self) -> None:
        review = good_review()
        review["screens"].pop()
        self.assert_error(review, "runs/loaded@W360: skipped")

    def test_unknown_screen_fails(self) -> None:
        review = good_review()
        review["screens"].append({"screen": "ghost/loaded@W360", "redundancy": "found"})
        self.assert_error(review, "not in the manifest")

    def test_found_without_a_cut_fails(self) -> None:
        review = good_review()
        review["findings"][0]["change"] = "move"
        review["findings"][0]["kind"] = "organisation"
        self.assert_error(review, "no remove/consolidate finding lists it")

    def test_none_without_justification_fails_the_schema(self) -> None:
        review = good_review()
        del review["screens"][2]["justification"]
        self.assert_error(review, "schema:")

    def test_justification_must_quote_the_screens_labels(self) -> None:
        review = good_review()
        review["screens"][2]["justification"] = "Nothing here repeats anything; every control on this page is needed " * 3
        self.assert_error(review, "justification quotes 0")

    def test_target_not_on_screen_fails(self) -> None:
        review = good_review()
        review["findings"][0]["targets"] = ["New chat", "Start thread"]
        self.assert_error(review, "'Start thread' is not a label")

    def test_listed_screen_without_a_target_fails(self) -> None:
        review = good_review()
        review["findings"][0]["screens"].append("runs/loaded@W360")
        self.assert_error(review, "lists runs/loaded@W360 but none of its targets")

    def test_vague_after_fails(self) -> None:
        review = good_review()
        review["findings"][0]["after"] = "Consider merging the two buttons into something cleaner."
        self.assert_error(review, "after is vague")

    def test_same_before_and_after_fails(self) -> None:
        review = good_review()
        review["findings"][0]["after"] = review["findings"][0]["before"]
        self.assert_error(review, "before and after are the same")

    def test_non_mobbin_reference_fails(self) -> None:
        review = good_review()
        review["findings"][0]["references"] = [dict(REF, url="https://dribbble.com/shots/1")]
        self.assert_error(review, "schema: findings/0/references/0/url")

    def test_missing_reference_fails(self) -> None:
        review = good_review()
        review["findings"][0]["references"] = []
        self.assert_error(review, "schema:")

    def test_short_after_fails(self) -> None:
        review = good_review()
        review["findings"][0]["after"] = "Merge them."
        self.assert_error(review, "schema:")

    def test_stale_digest_fails(self) -> None:
        review = good_review()
        review["manifestDigest"] = "0" * 64
        self.assert_error(review, "manifestDigest")

    def test_unknown_top_finding_fails(self) -> None:
        review = good_review()
        review["topFindings"] = ["F-nope"]
        self.assert_error(review, "unknown finding F-nope")

    def test_none_screen_cannot_also_be_cut(self) -> None:
        review = copy.deepcopy(good_review())
        review["screens"][0]["redundancy"] = "none"
        review["screens"][0]["justification"] = "New chat and Settings and New conversation " * 4
        self.assert_error(review, "yet a remove/consolidate finding lists it")


if __name__ == "__main__":
    unittest.main()
