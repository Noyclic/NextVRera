import base64
import csv
import hashlib
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from PIL import Image

import prepare_openimages_negative_palm_frames as negative


class NegativePalmFramePreparationTests(unittest.TestCase):
    def write_csv(self, path: Path, fieldnames: list[str], rows: list[dict]) -> None:
        with path.open("w", encoding="utf-8", newline="") as handle:
            writer = csv.DictWriter(handle, fieldnames=fieldnames)
            writer.writeheader()
            writer.writerows(rows)

    def set_up_dataset(self, root: Path):
        class_csv = root / "classes.csv"
        labels_csv = root / "labels.csv"
        boxes_csv = root / "boxes.csv"
        metadata_csv = root / "metadata.csv"
        positive_manifest = root / "positive.json"
        hand_mid = "/m/hand"
        self.write_csv(class_csv, ["LabelName", "DisplayName"], [
            {"LabelName": hand_mid, "DisplayName": "Human hand"},
            {"LabelName": "/m/person", "DisplayName": "Person"},
        ])
        self.write_csv(labels_csv, ["ImageID", "Source", "LabelName", "Confidence"], [
            {"ImageID": "neg-a", "Source": "verification", "LabelName": hand_mid, "Confidence": "0"},
            {"ImageID": "neg-b", "Source": "crowdsource-verification", "LabelName": hand_mid, "Confidence": "0"},
            {"ImageID": "neg-c", "Source": "machine", "LabelName": hand_mid, "Confidence": "0"},
            {"ImageID": "has-box", "Source": "verification", "LabelName": hand_mid, "Confidence": "0"},
            {"ImageID": "conflict", "Source": "verification", "LabelName": hand_mid, "Confidence": "0"},
            {"ImageID": "conflict", "Source": "crowdsource-verification", "LabelName": hand_mid, "Confidence": "1"},
            {"ImageID": "positive", "Source": "verification", "LabelName": hand_mid, "Confidence": "1"},
            {"ImageID": "wrong-class", "Source": "verification", "LabelName": "/m/person", "Confidence": "0"},
        ])
        self.write_csv(boxes_csv, ["ImageID", "LabelName"], [
            {"ImageID": "has-box", "LabelName": hand_mid},
        ])
        metadata_rows = []
        for image_id in ("neg-a", "neg-b", "neg-c", "has-box", "conflict", "positive"):
            metadata_rows.append({
                "ImageID": image_id, "Subset": "validation",
                "OriginalURL": f"https://images.example/{image_id}.jpg",
                "OriginalLandingURL": f"https://example/{image_id}",
                "License": "CC BY 2.0", "Author": "Test author", "Title": image_id, "Rotation": "0",
            })
        self.write_csv(metadata_csv, [
            "ImageID", "Subset", "OriginalURL", "OriginalLandingURL",
            "License", "Author", "Title", "Rotation",
        ], metadata_rows)
        positive_manifest.write_text(json.dumps({
            "split": "validation",
            "samples": [{"source_image_id": "positive"}],
        }), encoding="utf-8")
        return labels_csv, boxes_csv, class_csv, metadata_csv, positive_manifest

    def test_only_explicit_verified_absence_without_boxes_is_eligible(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = self.set_up_dataset(root)
            _, eligible, summary = negative.collect_negative_candidates(*args)
            ids = {item["source_image_id"] for item in eligible}
            self.assertEqual(ids, {"neg-a", "neg-b"})
            sources = {item["source_image_id"]: item["negative_sources"] for item in eligible}
            self.assertEqual(sources, {
                "neg-a": ["verification"],
                "neg-b": ["crowdsource-verification"],
            })
            self.assertEqual(eligible[0]["negative_evidence_rows"], [{
                "row_number": 2, "source": "verification", "label_name": "Human hand",
                "label_mid": "/m/hand", "confidence": 0,
            }])
            self.assertEqual(eligible[1]["negative_evidence_rows"], [{
                "row_number": 3, "source": "crowdsource-verification", "label_name": "Human hand",
                "label_mid": "/m/hand", "confidence": 0,
            }])
            self.assertEqual(set(summary["input_sha256"]), {
                "human_image_labels_csv", "human_hand_boxes_csv", "class_descriptions_csv",
                "image_metadata_csv", "positive_hand_manifest",
            })
            self.assertTrue(all(len(value) == 64 for value in summary["input_sha256"].values()))
            self.assertEqual(summary["rejected_counts"]["has_human_hand_box"], 1)
            self.assertEqual(summary["rejected_counts"]["overlaps_positive_hand_manifest"], 0)
            self.assertEqual(summary["rejected_counts"]["conflicting_positive_and_negative_evidence"], 1)

    def test_previous_review_ids_are_excluded_and_hash_is_recorded(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = self.set_up_dataset(root)
            previous_review = root / "previous-review.json"
            previous_review.write_text(json.dumps({
                "format": "NextVRera Palm negative-candidate visual review",
                "version": 1,
                "status": "complete",
                "reviewer": "test-reviewer",
                "reviewed_at_utc": "2026-12-07T00:00:00Z",
                "method": "human_visual_inspection",
                "candidate_manifest_sha256": "a" * 64,
                "frame_decisions": [{
                    "source_image_id": "6f" * 8,
                    "file": f'{"6f" * 8}.png',
                    "sha256": "b" * 64,
                    "decision": "no_hand_visible",
                }],
            }), encoding="utf-8")
            # Map one previously reviewed source ID onto an otherwise-eligible candidate.
            review = json.loads(previous_review.read_text(encoding="utf-8"))
            review["frame_decisions"][0]["source_image_id"] = "6e" * 8
            review["frame_decisions"][0]["file"] = f'{"6e" * 8}.png'
            previous_review.write_text(json.dumps(review), encoding="utf-8")
            ids, review_hash = negative.read_previous_review_image_ids(previous_review)
            args = list(args)
            _, eligible, summary = negative.collect_negative_candidates(
                *args, exclude_previous_image_ids={"neg-a"}, previous_review_sha256=review_hash
            )
            self.assertEqual({item["source_image_id"] for item in eligible}, {"neg-b"})
            self.assertEqual(summary["rejected_counts"]["overlaps_previous_negative_review"], 1)
            self.assertEqual(summary["input_sha256"]["previous_negative_review_json"], review_hash)
            self.assertEqual(ids, {"6e" * 8})

    def test_previous_review_validation_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "bad-review.json"
            path.write_text(json.dumps({
                "format": "NextVRera Palm negative-candidate visual review",
                "version": 1,
                "status": "pending",
                "frame_decisions": [],
            }), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "status=complete"):
                negative.read_previous_review_image_ids(path)

    def test_positive_hand_manifest_overlap_is_excluded(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = list(self.set_up_dataset(root))
            positive = json.loads(args[4].read_text())
            positive["samples"].append({"source_image_id": "neg-a"})
            args[4].write_text(json.dumps(positive))
            _, eligible, summary = negative.collect_negative_candidates(*args)
            self.assertEqual({x["source_image_id"] for x in eligible}, {"neg-b"})
            self.assertEqual(summary["rejected_counts"]["overlaps_positive_hand_manifest"], 1)

    def test_license_rotation_and_attribution_are_enforced(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = self.set_up_dataset(root)
            with args[3].open(encoding="utf-8") as handle:
                metadata = list(csv.DictReader(handle))
            for row in metadata:
                if row["ImageID"] == "neg-a":
                    row["License"] = "CC BY-NC 4.0"
                if row["ImageID"] == "neg-b":
                    row["Rotation"] = "90"
            self.write_csv(args[3], list(metadata[0].keys()), metadata)
            _, eligible, summary = negative.collect_negative_candidates(*args)
            self.assertEqual(eligible, [])
            self.assertEqual(summary["rejected_counts"]["license_mismatch"], 1)
            self.assertEqual(summary["rejected_counts"]["rotation_not_zero"], 1)

    def test_non_human_negative_label_is_never_used(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = list(self.set_up_dataset(root))
            with args[0].open("a", encoding="utf-8") as handle:
                handle.write("machine-only, machine, /m/hand, 0\n")
            _, eligible, _ = negative.collect_negative_candidates(*args)
            self.assertNotIn("machine-only", {x["source_image_id"] for x in eligible})

    def test_image_list_uses_validation_split_and_checks_minimum(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            candidates = [{"source_image_id": "a"}, {"source_image_id": "b"}]
            out = root / "images.txt"
            summary = negative.make_negative_image_list(candidates, out, min_samples=2)
            self.assertEqual(out.read_text(), "validation/a\nvalidation/b\n")
            self.assertEqual(summary["selected_count"], 2)
            with self.assertRaises(RuntimeError):
                negative.make_negative_image_list(candidates[:1], out, min_samples=2)

    def test_frames_include_evidence_license_and_letterbox_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = self.set_up_dataset(root)
            hand_mid, eligible, summary = negative.collect_negative_candidates(*args)
            images = root / "images"
            images.mkdir()
            for item in eligible:
                Image.new("RGB", (400, 200), (30, 60, 90)).save(images / f"{item['source_image_id']}.jpg")
            result = negative.prepare_negative_frames(eligible, hand_mid, summary, images, root / "frames", 2)
            self.assertEqual(result["frame_count"], 2)
            self.assertEqual(result["negative_evidence"]["confidence"], 0)
            self.assertEqual(
                result["negative_evidence"]["accepted_sources"],
                ["crowdsource-verification", "verification"],
            )
            self.assertTrue(all(frame["negative_confidence"] == 0 for frame in result["frames"]))
            self.assertTrue(all(frame["negative_sources"] for frame in result["frames"]))
            self.assertTrue(all(frame["negative_evidence_rows"] for frame in result["frames"]))
            self.assertEqual(result["source_summary"]["input_sha256"], summary["input_sha256"])
            self.assertTrue(all(frame["license_canonical"] == "cc by 2.0" for frame in result["frames"]))
            self.assertEqual(set(result["source_image_ids"]), {"neg-a", "neg-b"})
            self.assertTrue((root / "frames" / negative.NEGATIVE_MANIFEST_NAME).is_file())
            manifest = json.loads((root / "frames" / negative.NEGATIVE_MANIFEST_NAME).read_text(encoding="utf-8"))
            self.assertIn("pixel-level guarantee", manifest["limitations"][0])
            self.assertEqual(manifest["visual_review"]["status"], "pending")
            template_path = root / "frames" / negative.NEGATIVE_REVIEW_TEMPLATE_NAME
            self.assertTrue(template_path.is_file())
            template = json.loads(template_path.read_text(encoding="utf-8"))
            self.assertEqual(template["status"], "pending")
            self.assertEqual(template["method"], "human_visual_inspection")
            self.assertEqual(
                template["candidate_manifest_sha256"],
                hashlib.sha256((root / "frames" / negative.NEGATIVE_MANIFEST_NAME).read_bytes()).hexdigest(),
            )
            self.assertEqual(
                {item["source_image_id"] for item in template["frame_decisions"]},
                {"neg-a", "neg-b"},
            )
            self.assertTrue(all(item["decision"] == "pending" for item in template["frame_decisions"]))
            frame_hashes = {frame["source_image_id"]: frame["sha256"] for frame in result["frames"]}
            self.assertTrue(all(
                item["sha256"] == frame_hashes[item["source_image_id"]]
                for item in template["frame_decisions"]
            ))
            self.assertEqual(result["review_page"]["page"], negative.NEGATIVE_REVIEW_PAGE_NAME)
            review_page_path = root / "frames" / negative.NEGATIVE_REVIEW_PAGE_NAME
            self.assertTrue(review_page_path.is_file())
            html = review_page_path.read_text(encoding="utf-8")
            self.assertNotIn("src=\"http", html)
            self.assertIn("No hand visible", html)
            self.assertIn("Hand visible", html)
            self.assertIn("Uncertain", html)
            self.assertIn("not whether any arm-like body part is visible", html)
            self.assertIn("A bare upper arm, forearm, or wrist", html)
            self.assertIn("do not guess", html)
            payload_marker = '<script id="review-data" type="application/json">'
            payload_json = html.split(payload_marker, 1)[1].split("</script>", 1)[0]
            page_payload = json.loads(payload_json)
            self.assertEqual(
                page_payload["template"]["candidate_manifest_sha256"],
                template["candidate_manifest_sha256"],
            )
            self.assertEqual(len(page_payload["frames"]), 2)
            for item in page_payload["frames"]:
                self.assertEqual(
                    base64.b64decode(item["image_base64"]),
                    (root / "frames" / item["file"]).read_bytes(),
                )
            self.assertIn("Export completed review JSON", html)
            node = shutil.which("node")
            if node:
                script = html.split("<script>", 1)[1].split("</script>", 1)[0]
                script_path = root / "frames" / "review-page.js"
                script_path.write_text(script, encoding="utf-8")
                check = subprocess.run(
                    [node, "--check", str(script_path)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(check.returncode, 0, check.stderr)
            else:
                self.skipTest("Node.js is unavailable; browser-page syntax check skipped.")
            self.assertEqual(len(result["contact_sheets"]), 1)
            contact_sheet = root / "frames" / result["contact_sheets"][0]
            self.assertTrue(contact_sheet.is_file())
            with Image.open(contact_sheet) as sheet:
                self.assertEqual(sheet.size, (4 * 304, 4 * 292))
            with Image.open(root / "frames" / "neg-a.png") as image:
                self.assertEqual(image.size, (256, 256))

    def test_conflicting_labels_are_not_silently_resolved(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            args = list(self.set_up_dataset(root))
            with args[0].open("a", encoding="utf-8") as handle:
                handle.write("neg-a, verification, /m/hand, 1\n")
            _, eligible, summary = negative.collect_negative_candidates(*args)
            self.assertNotIn("neg-a", {x["source_image_id"] for x in eligible})
            self.assertGreaterEqual(summary["rejected_counts"]["conflicting_positive_and_negative_evidence"], 1)


if __name__ == "__main__":
    unittest.main()
