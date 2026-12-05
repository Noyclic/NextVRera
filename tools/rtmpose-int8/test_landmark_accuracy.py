from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from PIL import Image

from prepare_landmark_accuracy_smoke import build_smoke_manifest
from evaluate_landmark_accuracy import (
    KEYPOINT_NAMES,
    aggregate_scores,
    score_sample,
    validate_manifest,
    validate_sample_files,
)


class LandmarkAccuracyEvaluationTests(unittest.TestCase):
    def make_document(self, image_hash: str) -> dict:
        return {
            "schema_version": 1,
            "dataset": {
                "name": "Fixture hand landmarks",
                "license": "CC0-1.0",
                "source_url": "https://example.test/dataset",
                "attribution": "Synthetic unit-test fixture",
            },
            "split": "validation",
            "coordinate_space": "crop_256_pixels",
            "keypoint_names": list(KEYPOINT_NAMES),
            "samples": [{
                "image": "hand.png",
                "image_sha256": image_hash,
                "keypoints": [[float(index), float(index), 2] for index in range(21)],
            }],
        }

    def test_exact_predictions_have_zero_error_and_full_pck(self):
        points = [[float(i), float(i), 2] for i in range(21)]
        prediction = [[float(i), float(i)] for i in range(21)]
        result = score_sample(prediction, points)
        self.assertEqual(result["mean_error_px"], 0.0)
        self.assertEqual(result["pck_4px_percent"], 100.0)
        aggregate = aggregate_scores([result])
        self.assertEqual(aggregate["labelled_joint_count"], 21)
        self.assertEqual(aggregate["p95_error_px"], 0.0)
        self.assertEqual(aggregate["per_joint"]["wrist"]["labelled_joint_count"], 1)
        self.assertEqual(aggregate["per_joint"]["wrist"]["mean_error_px"], 0.0)
        self.assertEqual(aggregate["per_joint"]["thumb1"]["pck_4px_percent"], 100.0)

    def test_hidden_and_unlabelled_points_are_excluded(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        truth[0][2] = 0
        truth[1][2] = 1
        prediction = [[float(i + 100), float(i + 100)] for i in range(21)]
        prediction[0] = [0.0, 0.0]
        prediction[1] = [1.0, 1.0]
        result = score_sample(prediction, truth)
        self.assertEqual(result["labelled_joint_count"], 20)
        self.assertEqual(result["pck_4px_percent"], 5.0)

    def test_manifest_requires_exact_model_keypoint_order_and_license_metadata(self):
        document = self.make_document("a" * 64)
        self.assertEqual(len(validate_manifest(document)), 1)
        document["keypoint_names"] = list(reversed(KEYPOINT_NAMES))
        with self.assertRaisesRegex(ValueError, "keypoint_names"):
            validate_manifest(document)

    def test_manifest_rejects_path_traversal_and_bad_point_count(self):
        document = self.make_document("a" * 64)
        document["samples"][0]["image"] = "../outside.png"
        with self.assertRaisesRegex(ValueError, "inside the image directory"):
            validate_manifest(document)
        document = self.make_document("a" * 64)
        document["samples"][0]["keypoints"].pop()
        with self.assertRaisesRegex(ValueError, "exactly 21"):
            validate_manifest(document)

    def test_coco_wholebody_requires_and_preserves_per_image_license_provenance(self):
        document = self.make_document("a" * 64)
        document["dataset"]["source_dataset"] = "COCO-WholeBody"
        sample = document["samples"][0]
        sample.update({
            "source_image_id": "123",
            "source_annotation_id": "456",
            "source_image_url": "https://flickr.example/source/123",
            "image_license_id": "4",
            "image_license_name": "CC BY 4.0",
            "image_license_url": "https://creativecommons.org/licenses/by/4.0/",
            "hand_side": "left",
        })
        validated = validate_manifest(document)
        self.assertEqual(len(validated), 1)
        self.assertEqual(validated[0]["source_image_id"], "123")
        self.assertEqual(validated[0]["image_license_url"], "https://creativecommons.org/licenses/by/4.0/")
        self.assertEqual(validated[0]["hand_side"], "left")
        del sample["image_license_url"]
        with self.assertRaisesRegex(ValueError, "image_license_url"):
            validate_manifest(document)

    def test_manifest_requires_license_and_source_attribution(self):
        document = self.make_document("a" * 64)
        document["dataset"]["license"] = ""
        with self.assertRaisesRegex(ValueError, "license"):
            validate_manifest(document)

    def test_image_hash_and_dimensions_are_verified(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            image_path = root / "hand.png"
            Image.new("RGB", (256, 256), (20, 40, 60)).save(image_path)
            digest = hashlib.sha256(image_path.read_bytes()).hexdigest()
            samples = validate_manifest(self.make_document(digest))
            validate_sample_files(samples, root)
            image_path.write_bytes(b"tampered")
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                validate_sample_files(samples, root)

    def test_synthetic_smoke_manifest_requires_explicit_fixture_marker(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            images = root / "validation"
            images.mkdir()
            Image.new("RGB", (256, 256)).save(images / "synthetic.png")
            manifest = root / "manifest.json"
            with self.assertRaisesRegex(ValueError, "SMOKE_ONLY.txt"):
                build_smoke_manifest(images, manifest)
            (root / "SMOKE_ONLY.txt").write_text("SYNTHETIC DATA ONLY\\n", encoding="utf-8")
            document = build_smoke_manifest(images, manifest)
            self.assertTrue(document["smoke_only"])
            self.assertEqual(len(document["samples"][0]["keypoints"]), 21)
            self.assertEqual(json.loads(manifest.read_text())["dataset"]["name"], "Synthetic evaluator plumbing fixture")

    def test_manifest_rejects_non_boolean_smoke_marker(self):
        document = self.make_document("a" * 64)
        document["smoke_only"] = "yes"
        with self.assertRaisesRegex(ValueError, "smoke_only must be a boolean"):
            validate_manifest(document)

    def test_nonfinite_or_out_of_crop_keypoints_are_rejected(self):
        document = self.make_document("a" * 64)
        document["samples"][0]["keypoints"][3] = [float("nan"), 3, 2]
        with self.assertRaisesRegex(ValueError, "finite and inside"):
            validate_manifest(document)
        document = self.make_document("a" * 64)
        document["samples"][0]["keypoints"][3] = [256, 3, 2]
        with self.assertRaisesRegex(ValueError, "finite and inside"):
            validate_manifest(document)


    def test_accuracy_report_separates_occluded_and_visible_joints(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        truth[0][2] = 1
        prediction = [[float(i), float(i)] for i in range(21)]
        prediction[0] = [10.0, 0.0]
        prediction[1] = [1.0, 1.0]
        scored = score_sample(prediction, truth)
        aggregate = aggregate_scores([scored])
        self.assertEqual(aggregate["by_visibility"]["labelled_occluded"]["labelled_joint_count"], 1)
        self.assertEqual(aggregate["by_visibility"]["labelled_occluded"]["mean_error_px"], 10.0)
        self.assertEqual(aggregate["by_visibility"]["visible"]["labelled_joint_count"], 20)
        self.assertEqual(aggregate["by_visibility"]["visible"]["mean_error_px"], 0.0)
        self.assertEqual(aggregate["labelled_joint_count"], 21)

    def test_accuracy_scorer_rejects_invalid_visibility_instead_of_truncating(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        prediction = [[float(i), float(i)] for i in range(21)]
        truth[4][2] = 1.5
        with self.assertRaisesRegex(ValueError, "Visibility"):
            score_sample(prediction, truth)
        truth[4][2] = True
        with self.assertRaisesRegex(ValueError, "Visibility"):
            score_sample(prediction, truth)

    def test_manifest_and_scorer_reject_float_visibility_even_when_integral(self):
        document = self.make_document("a" * 64)
        document["samples"][0]["keypoints"][0][2] = 1.0
        with self.assertRaisesRegex(ValueError, "visibility must be 0, 1, or 2"):
            validate_manifest(document)
        truth = [[float(i), float(i), 2] for i in range(21)]
        truth[0][2] = 2.0
        prediction = [[float(i), float(i)] for i in range(21)]
        with self.assertRaisesRegex(ValueError, "Visibility"):
            score_sample(prediction, truth)

    def test_scorer_rejects_boolean_coordinates(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        prediction = [[float(i), float(i)] for i in range(21)]
        prediction[2] = [True, 2.0]
        with self.assertRaisesRegex(ValueError, "Boolean coordinate"):
            score_sample(prediction, truth)

    def test_accuracy_scorer_rejects_nonfinite_prediction_coordinates(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        prediction = [[float(i), float(i)] for i in range(21)]
        prediction[9] = [float("nan"), 9.0]
        with self.assertRaisesRegex(ValueError, "Non-finite"):
            score_sample(prediction, truth)

    def test_unlabelled_joint_is_explicitly_reported_without_fake_zero_error(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        truth[20][2] = 0
        prediction = [[float(i), float(i)] for i in range(21)]
        scored = score_sample(prediction, truth)
        aggregate = aggregate_scores([scored])
        self.assertEqual(aggregate["per_joint"]["pinky_finger4"]["status"], "NO_LABELS")
        self.assertEqual(aggregate["per_joint"]["pinky_finger4"]["labelled_joint_count"], 0)
        self.assertEqual(aggregate["by_visibility"]["labelled_occluded"]["status"], "NO_LABELS")


if __name__ == "__main__":
    unittest.main()
