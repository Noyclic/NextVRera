from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from PIL import Image

from prepare_coco_wholebody_hand_validation import (
    build_candidates,
    prepare_coco_wholebody_hand_validation,
    transform_keypoints,
)
from evaluate_landmark_accuracy import validate_manifest, validate_sample_files


class CocoWholeBodyHandImportTests(unittest.TestCase):
    def make_source(self, root: Path) -> tuple[Path, Path]:
        images_dir = root / "images"
        images_dir.mkdir()
        Image.new("RGB", (100, 100), (155, 110, 75)).save(images_dir / "person.jpg")

        points = []
        for index in range(21):
            points.extend([30 + (index % 5) * 5, 35 + (index % 4) * 5, 2])
        doc = {
            "licenses": [{"id": 4, "name": "CC BY 4.0", "url": "https://creativecommons.org/licenses/by/4.0/"}],
            "images": [{
                "id": 10,
                "file_name": "person.jpg",
                "width": 100,
                "height": 100,
                "license": 4,
                "flickr_url": "https://flickr.example/image/10",
                "coco_url": "https://coco.example/image/10",
            }],
            "annotations": [{
                "id": 20,
                "image_id": 10,
                "lefthand_valid": True,
                "lefthand_box": [20, 20, 50, 55],
                "lefthand_kpts": points,
                "righthand_valid": False,
                "righthand_box": [0, 0, 0, 0],
                "righthand_kpts": [0] * 63,
            }],
        }
        annotations = root / "wholebody.json"
        annotations.write_text(json.dumps(doc), encoding="utf-8")
        return images_dir, annotations

    def test_requires_explicit_noncommercial_acknowledgement(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            images_dir, annotations = self.make_source(root)
            with self.assertRaisesRegex(PermissionError, "research/non-commercial"):
                prepare_coco_wholebody_hand_validation(
                    annotations, images_dir, root / "out", "validation", False
                )

    def test_imports_crop_points_and_per_image_license_provenance(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            images_dir, annotations = self.make_source(root)
            output_dir = root / "prepared"
            result = prepare_coco_wholebody_hand_validation(
                annotations_path=annotations,
                images_dir=images_dir,
                output_dir=output_dir,
                split="validation",
                allow_research_noncommercial=True,
                hand_side="both",
                max_samples=8,
                min_samples=1,
                min_visible_keypoints=12,
            )
            self.assertEqual(result["status"], "PASS")
            self.assertEqual(result["saved_count"], 1)
            sample = result["samples"][0]
            self.assertEqual(sample["hand_side"], "left")
            self.assertEqual(sample["image_license_id"], "4")
            self.assertEqual(sample["image_license_url"], "https://creativecommons.org/licenses/by/4.0/")
            self.assertEqual(len(sample["keypoints"]), 21)
            samples = validate_manifest(result)
            validate_sample_files(samples, output_dir)
            self.assertEqual(Image.open(output_dir / sample["image"]).size, (256, 256))

    def test_candidate_builder_accepts_documented_integer_validity_flags(self):
        doc = {
            "licenses": [{"id": 4, "name": "CC BY 4.0", "url": "https://creativecommons.org/licenses/by/4.0/"}],
            "images": [{
                "id": 1, "file_name": "x.jpg", "width": 100, "height": 100,
                "license": 4, "flickr_url": "https://flickr.example/x",
            }],
            "annotations": [{
                "id": 2, "image_id": 1,
                "lefthand_valid": 1,
                "lefthand_box": [10, 10, 60, 60],
                "lefthand_kpts": sum(([20, 20, 2] for _ in range(21)), []),
                "righthand_valid": 0,
                "righthand_box": [10, 10, 60, 60],
                "righthand_kpts": sum(([20, 20, 2] for _ in range(21)), []),
            }],
        }
        candidates, summary = build_candidates(doc, "both")
        self.assertEqual(len(candidates), 1)
        self.assertEqual(candidates[0]["hand_side"], "left")
        self.assertEqual(summary["skipped_counts"]["right_invalid_or_unlabelled"], 1)

    def test_candidate_builder_rejects_out_of_domain_validity_flags(self):
        doc = {
            "licenses": [],
            "images": [{"id": 1, "file_name": "x.jpg", "width": 100, "height": 100}],
            "annotations": [{
                "id": 2, "image_id": 1,
                "lefthand_valid": 2,
                "lefthand_box": [10, 10, 60, 60],
                "lefthand_kpts": sum(([20, 20, 2] for _ in range(21)), []),
            }],
        }
        candidates, summary = build_candidates(doc, "left")
        self.assertEqual(candidates, [])
        self.assertEqual(summary["skipped_counts"]["left_invalid_or_unlabelled"], 1)

    def test_candidate_builder_rejects_missing_per_image_license_record(self):
        doc = {
            "licenses": [],
            "images": [{
                "id": 1, "file_name": "x.jpg", "width": 100, "height": 100,
                "license": 99, "flickr_url": "https://flickr.example/x",
            }],
            "annotations": [{
                "id": 2, "image_id": 1, "lefthand_valid": True,
                "lefthand_box": [10, 10, 60, 60],
                "lefthand_kpts": sum(([20, 20, 2] for _ in range(21)), []),
            }],
        }
        candidates, summary = build_candidates(doc, "left")
        self.assertEqual(candidates, [])
        self.assertEqual(summary["skipped_counts"]["left_missing_image_license_metadata"], 1)

    def test_keypoint_transform_uses_pixel_center_mapping_and_hides_outside_points(self):
        points = sum(([25, 25, 2] for _ in range(21)), [])
        points[3:6] = [1000, 1000, 2]
        transformed = transform_keypoints(points, 10, 10, 80, 12)
        scale = 256 / 80
        expected = (25 - 10 + 0.5) * scale - 0.5
        self.assertAlmostEqual(transformed[0][0], expected)
        self.assertEqual(transformed[1], [0.0, 0.0, 0])

    def test_crop_geometry_matches_shared_openimages_crop_transform(self):
        from prepare_coco_wholebody_hand_validation import crop_geometry
        width, height = 100, 80
        box = [0.123, 0.21, 0.667, 0.88]
        left, top, side = crop_geometry(width, height, box, 1.25)
        left_px, right_px = box[0] * width, box[2] * width
        top_px, bottom_px = box[1] * height, box[3] * height
        expected_side = max(16, int(round(max(right_px-left_px, bottom_px-top_px) * 1.25)))
        self.assertEqual(side, expected_side)
        self.assertEqual(left, int(round((left_px+right_px)/2 - side/2)))
        self.assertEqual(top, int(round((top_px+bottom_px)/2 - side/2)))


if __name__ == "__main__":
    unittest.main()
