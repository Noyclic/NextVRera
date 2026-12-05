from __future__ import annotations

import unittest

from PIL import Image

from prepare_coco_wholebody_hand_validation import (
    build_candidates,
    choose_candidates,
    crop_geometry,
    transform_keypoints,
)
from prepare_openimages_hand_rois import make_runtime_square_hand_crop


def make_document(width=640, height=480):
    points = []
    for index in range(21):
        points.extend([100.0 + index, 120.0 + index, 2 if index else 1])
    annotation = {
        "id": 77,
        "image_id": 11,
        "lefthand_valid": True,
        "lefthand_box": [80.0, 90.0, 100.0, 120.0],
        "lefthand_kpts": points,
        "righthand_valid": False,
        "righthand_box": [0, 0, 0, 0],
        "righthand_kpts": [0] * 63,
    }
    return {
        "images": [{
            "id": 11,
            "width": width,
            "height": height,
            "file_name": "train/image.jpg",
            "license": 4,
            "flickr_url": "https://flickr.example/image/11",
        }],
        "annotations": [annotation],
        "licenses": [{
            "id": 4,
            "name": "CC BY 4.0",
            "url": "https://creativecommons.org/licenses/by/4.0/",
        }],
    }


class CocoWholeBodyPreparationTests(unittest.TestCase):
    def test_build_candidates_keeps_only_explicitly_valid_hand_side(self):
        candidates, summary = build_candidates(make_document(), "both")
        self.assertEqual(len(candidates), 1)
        self.assertEqual(candidates[0]["hand_side"], "left")
        self.assertEqual(candidates[0]["source_annotation_id"], "77")
        self.assertEqual(summary["candidate_count"], 1)
        self.assertEqual(summary["skipped_counts"]["right_invalid_or_unlabelled"], 1)

    def test_fractional_image_dimensions_are_not_silently_truncated(self):
        candidates, summary = build_candidates(make_document(width=640.5), "left")
        self.assertEqual(candidates, [])
        self.assertEqual(
            summary["skipped_counts"]["left_bad_image_or_box_metadata"], 1
        )

    def test_unsafe_source_path_is_rejected(self):
        document = make_document()
        document["images"][0]["file_name"] = "../outside.jpg"
        candidates, summary = build_candidates(document, "left")
        self.assertEqual(candidates, [])
        self.assertEqual(summary["skipped_counts"]["left_unsafe_source_path"], 1)

    def test_missing_image_license_metadata_is_rejected(self):
        document = make_document()
        document["licenses"] = []
        candidates, summary = build_candidates(document, "left")
        self.assertEqual(candidates, [])
        self.assertEqual(
            summary["skipped_counts"]["left_missing_image_license_metadata"], 1
        )

    def test_crop_transform_preserves_occluded_and_visible_classes(self):
        raw = []
        for index in range(21):
            raw.extend([10.0 + index, 20.0 + index, 1 if index == 0 else 2])
        result = transform_keypoints(raw, 0, 0, 64, min_visible=21)
        self.assertEqual(result[0][2], 1)
        self.assertEqual(result[1][2], 2)
        self.assertAlmostEqual(result[0][0], (10.0 + 0.5) * 4.0 - 0.5)
        self.assertAlmostEqual(result[0][1], (20.0 + 0.5) * 4.0 - 0.5)

    def test_crop_transform_rejects_non_integer_visibility(self):
        raw = []
        for index in range(21):
            raw.extend([10.0 + index, 20.0 + index, 2])
        raw[2] = 1.0
        with self.assertRaisesRegex(ValueError, "COCO integer 0, 1, or 2"):
            transform_keypoints(raw, 0, 0, 64, min_visible=1)

    def test_crop_transform_drops_outside_points_and_enforces_minimum(self):
        raw = []
        for index in range(21):
            raw.extend([10.0 + index, 20.0 + index, 2])
        raw[0:3] = [-100.0, -100.0, 2]
        with self.assertRaisesRegex(ValueError, "required minimum"):
            transform_keypoints(raw, 0, 0, 32, min_visible=21)
        result = transform_keypoints(raw, 0, 0, 64, min_visible=20)
        self.assertEqual(result[0], [0.0, 0.0, 0])
        self.assertEqual(sum(point[2] > 0 for point in result), 20)

    def test_crop_geometry_uses_integer_origin_and_context_scale(self):
        left, top, side = crop_geometry(
            640, 480, [0.125, 0.25, 0.375, 0.5], 1.25
        )
        self.assertEqual((left, top, side), (60, 80, 200))

    def test_crop_geometry_matches_real_crop_padding_at_image_edges(self):
        image = Image.new("RGB", (100, 80), (20, 40, 60))
        normalized_box = [0.0, 0.1, 0.2, 0.3]
        left, top, side = crop_geometry(100, 80, normalized_box, 2.0)
        self.assertEqual((left, top, side), (0, 0, 64))
        crop, runtime_geometry = make_runtime_square_hand_crop(
            image, normalized_box, context_scale=2.0
        )
        self.assertEqual(runtime_geometry, (0, 0, 64))
        self.assertEqual(crop.size, (256, 256))
        self.assertEqual(crop.getpixel((0, 0)), (20, 40, 60))
        self.assertEqual(crop.getpixel((128, 128)), (20, 40, 60))

    def test_candidate_sampling_is_reproducible_and_bounded(self):
        candidates = [{"id": str(index)} for index in range(50)]
        first = choose_candidates(candidates, maximum=12, seed=991)
        second = choose_candidates(candidates, maximum=12, seed=991)
        self.assertEqual(first, second)
        self.assertEqual(len(first), 12)
        self.assertTrue(all(item in candidates for item in first))

    def test_candidate_sampling_rejects_non_positive_limit(self):
        with self.assertRaisesRegex(ValueError, "maximum must be positive"):
            choose_candidates([{"id": "one"}], maximum=0, seed=1)


if __name__ == "__main__":
    unittest.main()
