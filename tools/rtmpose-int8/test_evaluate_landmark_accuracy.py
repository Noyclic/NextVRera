from __future__ import annotations
import unittest
from evaluate_landmark_accuracy import (
    KEYPOINT_NAMES, aggregate_scores, aggregate_vera_hand_scale_metrics,
    score_sample, summarize_vera_hand_scale_metrics, validate_manifest,
)

class LandmarkVisibilitySemanticsTests(unittest.TestCase):
    def make_doc(self, visibility=2):
        return {
            "schema_version": 1, "split": "test", "coordinate_space": "crop_256_pixels",
            "visibility_semantics": "unstratified_annotated_points", "keypoint_names": list(KEYPOINT_NAMES),
            "dataset": {"name": "VERA-Hand fixture", "source_dataset": "VERA-Hand",
                "license": "CC BY 4.0", "source_url": "https://github.com/GibranBenitez/VERA-Hand",
                "attribution": "VERA-Hand and IPN Hand authors"},
            "samples": [{"image": "frame.png", "image_sha256": "a" * 64,
                "keypoints": [[float(i), float(i), visibility] for i in range(21)],
                "source_video_id": "video_01", "source_image_id": "video_01_000001.jpg",
                "hand_side": "right"}],
        }

    def test_unstratified_manifest_preserves_provenance(self):
        sample = validate_manifest(self.make_doc())[0]
        self.assertEqual(sample["source_video_id"], "video_01")
        self.assertEqual(sample["hand_side"], "right")

    def test_unstratified_labels_disable_visibility_breakdown(self):
        truth = [[float(i), float(i), 2] for i in range(21)]
        pred = [[float(i), float(i)] for i in range(21)]
        report = aggregate_scores([score_sample(pred, truth)],
            visibility_semantics="unstratified_annotated_points")
        self.assertEqual(report["labelled_joint_count"], 21)
        self.assertEqual(report["by_visibility"]["status"], "NOT_AVAILABLE")

    def test_unstratified_manifest_rejects_occlusion_guess(self):
        with self.assertRaisesRegex(ValueError, "must use visibility 0 or 2"):
            validate_manifest(self.make_doc(visibility=1))

    def test_coco_visibility_breakdown_is_unchanged(self):
        truth = [[float(i), float(i), 1 if i % 2 else 2] for i in range(21)]
        pred = [[float(i), float(i)] for i in range(21)]
        report = aggregate_scores([score_sample(pred, truth)], visibility_semantics="coco_visibility")
        self.assertEqual(report["by_visibility"]["labelled_occluded"]["labelled_joint_count"], 10)
        self.assertEqual(report["by_visibility"]["visible"]["labelled_joint_count"], 11)

    def test_vera_hand_scale_normalization_maps_crop_error_to_source_pixels(self):
        scored = {"_joint_errors_by_index": {0: 4.0, 1: 8.0}}
        sample = {"hand_size_px": 20.0, "hand_size_source": "wrist_to_middle_mcp", "crop_side_px": 128}
        report = summarize_vera_hand_scale_metrics(scored, sample)
        self.assertAlmostEqual(report["normalized_mpjpe"], 0.15)
        self.assertEqual(report["pck"]["0.10"]["correct"], 1)
        self.assertEqual(report["pck"]["0.10"]["eligible"], 2)
        self.assertEqual(report["pck"]["0.10"]["percent"], 50.0)
        self.assertEqual(report["pck"]["0.02"]["correct"], 0)

    def test_vera_hand_scale_aggregate_is_micro_and_reports_missing_scales(self):
        scored = [
            {"_joint_errors_by_index": {0: 4.0, 1: 8.0}},
            {"_joint_errors_by_index": {0: 0.0}},
        ]
        samples = [
            {"hand_size_px": 20.0, "crop_side_px": 128},
            {"hand_size_px": None, "crop_side_px": 128},
        ]
        report = aggregate_vera_hand_scale_metrics(scored, samples)
        self.assertEqual(report["status"], "MEASURED")
        self.assertEqual(report["aggregation"], "micro_over_all_labelled_keypoints_with_resolved_hand_scale")
        self.assertEqual(report["hands_with_scale"], 1)
        self.assertEqual(report["hands_without_scale"], 1)
        self.assertEqual(report["labelled_joint_count"], 2)
        self.assertEqual(report["pck"]["0.10"]["percent"], 50.0)

    def test_vera_hand_scale_metrics_are_unavailable_without_valid_scale(self):
        scored = {"_joint_errors_by_index": {0: 1.0}}
        self.assertIsNone(summarize_vera_hand_scale_metrics(scored, {"hand_size_px": None, "crop_side_px": 128}))
        report = aggregate_vera_hand_scale_metrics([scored], [{"hand_size_px": None, "crop_side_px": 128}])
        self.assertEqual(report["status"], "NO_HAND_SCALE")
        self.assertEqual(report["hands_without_scale"], 1)

    def test_vera_hand_manifest_rejects_invalid_scale_metadata(self):
        doc = self.make_doc()
        doc["samples"][0].update({"hand_size_px": 0.0, "crop_side_px": 128})
        with self.assertRaisesRegex(ValueError, "finite and positive"):
            validate_manifest(doc)
        doc = self.make_doc()
        doc["samples"][0].update({"hand_size_px": 20.0, "crop_side_px": 128.0})
        with self.assertRaisesRegex(ValueError, "positive JSON integer"):
            validate_manifest(doc)

    def test_duplicate_crop_hashes_are_allowed_only_for_vera_test(self):
        doc = self.make_doc()
        doc["allow_duplicate_image_content"] = True
        duplicate = dict(doc["samples"][0])
        duplicate["image"] = "frame2.png"
        doc["samples"].append(duplicate)
        self.assertEqual(len(validate_manifest(doc)), 2)

        doc.pop("allow_duplicate_image_content")
        with self.assertRaisesRegex(ValueError, "Duplicate image SHA-256"):
            validate_manifest(doc)

        doc = self.make_doc()
        doc["allow_duplicate_image_content"] = True
        doc["split"] = "validation"
        with self.assertRaisesRegex(ValueError, "only permitted for the held-out VERA-Hand test split"):
            validate_manifest(doc)

    def test_duplicate_crop_flag_rejects_non_boolean_and_other_datasets(self):
        doc = self.make_doc()
        doc["allow_duplicate_image_content"] = 1
        with self.assertRaisesRegex(ValueError, "must be a boolean"):
            validate_manifest(doc)
        doc = self.make_doc()
        doc["allow_duplicate_image_content"] = True
        doc["dataset"]["source_dataset"] = "COCO-WholeBody"
        with self.assertRaisesRegex(ValueError, "only permitted for the held-out VERA-Hand test split"):
            validate_manifest(doc)

if __name__ == "__main__":
    unittest.main()
