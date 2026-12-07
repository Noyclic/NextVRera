from __future__ import annotations
import unittest
from evaluate_landmark_accuracy import KEYPOINT_NAMES, aggregate_scores, score_sample, validate_manifest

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

if __name__ == "__main__":
    unittest.main()
