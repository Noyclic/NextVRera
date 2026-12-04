from __future__ import annotations

import csv
import json
import tempfile
import unittest
from pathlib import Path

from PIL import Image

from prepare_openimages_hand_rois import (
    DEFAULT_CONTEXT_SCALE,
    MANIFEST_NAME,
    collect_hand_candidates,
    make_square_hand_crop,
    prepare_hand_rois,
)


class OpenImagesHandRoiPreparationTests(unittest.TestCase):
    def test_default_context_scale_matches_pinned_mmpose_pipeline(self):
        self.assertEqual(DEFAULT_CONTEXT_SCALE, 1.25)

    def write_fixture(self, root: Path):
        class_csv = root / "classes.csv"
        boxes_csv = root / "boxes.csv"
        metadata_csv = root / "metadata.csv"
        image_root = root / "images"
        image_root.mkdir()
        Image.new("RGB", (120, 80), (180, 90, 40)).save(image_root / "hand001.jpg")

        with class_csv.open("w", newline="", encoding="utf-8") as handle:
            writer = csv.writer(handle)
            writer.writerow(["LabelName", "DisplayName"])
            writer.writerow(["/m/fakehand", "Human hand"])
            writer.writerow(["/m/fakeperson", "Person"])

        box_fields = [
            "ImageID", "Source", "LabelName", "Confidence",
            "XMin", "XMax", "YMin", "YMax",
            "IsOccluded", "IsTruncated", "IsGroupOf", "IsDepiction", "IsInside",
        ]
        rows = [
            {
                "ImageID": "hand001", "Source": "xclick", "LabelName": "/m/fakehand",
                "Confidence": "1", "XMin": "0.25", "XMax": "0.75",
                "YMin": "0.10", "YMax": "0.90", "IsOccluded": "0",
                "IsTruncated": "0", "IsGroupOf": "0", "IsDepiction": "0",
                "IsInside": "0",
            },
            {
                "ImageID": "cartoon1", "Source": "xclick", "LabelName": "/m/fakehand",
                "Confidence": "1", "XMin": "0.1", "XMax": "0.9",
                "YMin": "0.1", "YMax": "0.9", "IsOccluded": "0",
                "IsTruncated": "0", "IsGroupOf": "0", "IsDepiction": "1",
                "IsInside": "0",
            },
            {
                "ImageID": "lowconf1", "Source": "xclick", "LabelName": "/m/fakehand",
                "Confidence": "0.5", "XMin": "0.1", "XMax": "0.9",
                "YMin": "0.1", "YMax": "0.9", "IsOccluded": "0",
                "IsTruncated": "0", "IsGroupOf": "0", "IsDepiction": "0",
                "IsInside": "0",
            },
        ]
        with boxes_csv.open("w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=box_fields)
            writer.writeheader()
            writer.writerows(rows)

        metadata_fields = [
            "ImageID", "Subset", "OriginalURL", "OriginalLandingURL",
            "License", "Author", "Title", "Rotation",
        ]
        with metadata_csv.open("w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=metadata_fields)
            writer.writeheader()
            writer.writerow({
                "ImageID": "hand001", "Subset": "train",
                "OriginalURL": "https://images.example/hand001.jpg",
                "OriginalLandingURL": "https://source.example/hand001",
                "License": "https://creativecommons.org/licenses/by/2.0/", "Author": "Example Author",
                "Title": "Hand sample", "Rotation": "0",
            })
        return class_csv, boxes_csv, metadata_csv, image_root

    def test_creates_square_crop_and_attribution_manifest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            classes, boxes, metadata, images = self.write_fixture(root)
            output = root / "calibration"
            manifest = prepare_hand_rois(
                "train", boxes, classes, metadata, images, output,
                max_samples=8, min_samples=1,
            )
            crop_path = output / "hand001.jpg"
            self.assertTrue(crop_path.is_file())
            with Image.open(crop_path) as crop:
                self.assertEqual(crop.size, (256, 256))
            self.assertEqual(manifest["status"], "PASS")
            self.assertEqual(manifest["context_scale"], 1.25)
            self.assertEqual(manifest["annotation_scope"], "human_hand_bounding_boxes_only")
            self.assertFalse(manifest["landmark_ground_truth_available"])
            self.assertEqual(manifest["validation_scope"], "calibration_and_fp32_vs_int8_parity_only")
            self.assertEqual(
                manifest["samples"][0]["license"],
                "https://creativecommons.org/licenses/by/2.0/",
            )
            self.assertEqual(manifest["samples"][0]["license_canonical"], "cc by 2.0")
            self.assertEqual(manifest["samples"][0]["author"], "Example Author")
            parsed = json.loads((output / MANIFEST_NAME).read_text())
            self.assertEqual(parsed["samples"][0]["source_image_id"], "hand001")

    def test_filters_depiction_and_low_confidence(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            classes, boxes, metadata, _ = self.write_fixture(root)
            mid, eligible, summary = collect_hand_candidates(
                "train", boxes, classes, metadata
            )
            self.assertEqual(mid, "/m/fakehand")
            self.assertEqual([x["source_image_id"] for x in eligible], ["hand001"])
            self.assertEqual(summary["rejected_counts"]["nonzero_quality_flag"], 1)
            self.assertEqual(summary["rejected_counts"]["low_confidence"], 1)

    def test_image_list_only_matches_official_downloader_format(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            classes, boxes, metadata, _ = self.write_fixture(root)
            image_list = root / "hand-images.txt"
            report = prepare_hand_rois(
                "train", boxes, classes, metadata,
                images_dir=None, output_dir=None,
                max_samples=8, min_samples=1,
                image_list_output=image_list, image_list_only=True,
            )
            self.assertEqual(report["status"], "IMAGE_LIST_READY")
            self.assertEqual(image_list.read_text(), "train/hand001\n")

    def test_square_crop_pads_at_image_edges(self):
        crop = make_square_hand_crop(
            Image.new("RGB", (100, 50), (255, 0, 0)), [0.0, 0.2, 0.3, 0.8]
        )
        self.assertEqual(crop.size, (256, 256))
        self.assertEqual(crop.mode, "RGB")

    def test_stale_output_directory_is_not_mixed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            classes, boxes, metadata, images = self.write_fixture(root)
            output = root / "calibration"
            output.mkdir()
            (output / "old.jpg").write_bytes(b"stale")
            with self.assertRaises(FileExistsError):
                prepare_hand_rois(
                    "train", boxes, classes, metadata, images, output,
                    max_samples=8, min_samples=1,
                )


    def test_noncommercial_license_uri_is_excluded(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            classes, boxes, metadata, _ = self.write_fixture(root)
            text = metadata.read_text(encoding="utf-8")
            metadata.write_text(
                text.replace(
                    "https://creativecommons.org/licenses/by/2.0/",
                    "https://creativecommons.org/licenses/by-nc/2.0/",
                ),
                encoding="utf-8",
            )
            _, eligible, summary = collect_hand_candidates(
                "train", boxes, classes, metadata
            )
            self.assertEqual(eligible, [])
            self.assertEqual(summary["rejected_counts"]["license_mismatch"], 1)


if __name__ == "__main__":
    unittest.main()
