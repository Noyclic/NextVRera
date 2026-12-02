import hashlib
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from export_rtmpose_hand_int8 import (
    audit_image_directory,
    cross_split_duplicate_hashes,
    select_image_entries,
)


class RtmposeDatasetAuditTests(unittest.TestCase):
    def make_image(self, path: Path, size=(96, 96), color=(12, 34, 56)):
        path.parent.mkdir(parents=True, exist_ok=True)
        Image.new("RGB", size, color).save(path)

    def test_audit_records_dimensions_and_sha256(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_image(root / "hand-a.png")
            entries = audit_image_directory(root)
            self.assertEqual(len(entries), 1)
            self.assertEqual(entries[0]["width"], 96)
            self.assertEqual(entries[0]["height"], 96)
            self.assertEqual(
                entries[0]["sha256"],
                hashlib.sha256((root / "hand-a.png").read_bytes()).hexdigest(),
            )

    def test_audit_rejects_non_square_crop(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_image(root / "wide.png", size=(128, 96))
            with self.assertRaisesRegex(ValueError, "must be square"):
                audit_image_directory(root)

    def test_audit_rejects_too_small_crop(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_image(root / "tiny.png", size=(32, 32))
            with self.assertRaisesRegex(ValueError, "too small"):
                audit_image_directory(root)

    def test_audit_rejects_corrupt_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "broken.png").write_bytes(b"not an image")
            with self.assertRaisesRegex(ValueError, "cannot decode image"):
                audit_image_directory(root)

    def test_audit_rejects_duplicate_content_inside_split(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_image(root / "one.png")
            (root / "two.png").write_bytes((root / "one.png").read_bytes())
            with self.assertRaisesRegex(ValueError, "duplicate image content"):
                audit_image_directory(root)

    def test_sampling_is_reproducible_without_replacement(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for index in range(20):
                self.make_image(
                    root / f"{index:02}.png",
                    color=(index, (index * 3) % 255, (index * 7) % 255),
                )
            inventory = audit_image_directory(root)
            first = select_image_entries(inventory, 8, 12345)
            second = select_image_entries(inventory, 8, 12345)
            self.assertEqual(
                [item["sha256"] for item in first],
                [item["sha256"] for item in second],
            )
            self.assertEqual(len(first), 8)
            self.assertEqual(len({item["sha256"] for item in first}), 8)
            self.assertEqual(
                [item["path"] for item in first],
                sorted(item["path"] for item in first),
            )

    def test_sampling_caps_at_available_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_image(root / "one.png")
            inventory = audit_image_directory(root)
            self.assertEqual(len(select_image_entries(inventory, 50, 1)), 1)

    def test_cross_split_leakage_detects_same_content_with_different_names(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            left = root / "calibration"
            right = root / "validation"
            self.make_image(left / "left.png")
            self.make_image(right / "renamed.png")
            calibration = audit_image_directory(left)
            validation = audit_image_directory(right)
            self.assertEqual(
                cross_split_duplicate_hashes(calibration, validation),
                [calibration[0]["sha256"]],
            )

    def test_cross_split_accepts_disjoint_images(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            left = root / "calibration"
            right = root / "validation"
            self.make_image(left / "left.png", color=(1, 2, 3))
            self.make_image(right / "right.png", color=(4, 5, 6))
            self.assertEqual(
                cross_split_duplicate_hashes(
                    audit_image_directory(left), audit_image_directory(right)
                ),
                [],
            )


if __name__ == "__main__":
    unittest.main()
