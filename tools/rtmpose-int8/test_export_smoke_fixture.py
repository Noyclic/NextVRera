import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare_export_smoke_data import build_dataset


class ExportSmokeFixtureTests(unittest.TestCase):
    def test_builds_separate_square_nonidentical_splits(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "fixture"
            build_dataset(root, calibration_count=4, validation_count=3, seed=77)
            calibration = sorted((root / "calibration").glob("*.png"))
            validation = sorted((root / "validation").glob("*.png"))
            self.assertEqual(len(calibration), 4)
            self.assertEqual(len(validation), 3)
            self.assertTrue((root / "SMOKE_ONLY.txt").is_file())
            hashes = set()
            for path in calibration + validation:
                with Image.open(path) as image:
                    self.assertEqual(image.size, (256, 256))
                    image.verify()
                hashes.add(path.read_bytes())
            self.assertEqual(len(hashes), 7)

    def test_refuses_to_overwrite_nonempty_fixture(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "fixture"
            build_dataset(root, calibration_count=2, validation_count=2, seed=1)
            with self.assertRaisesRegex(ValueError, "Refusing to overwrite"):
                build_dataset(root, calibration_count=2, validation_count=2, seed=1)


if __name__ == "__main__":
    unittest.main()
