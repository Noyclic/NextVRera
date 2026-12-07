from __future__ import annotations
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from PIL import Image
from prepare_vera_hand_validation import (
    build_hand_size_fallbacks, hand_size_from_points, prepare, parse_frame_name,
    parse_hand, resolve_hand_size,
)

def hand(side=1, offset=0):
    pts = [[180 + offset + (i % 5) * 12, 120 + (i // 5) * 16] for i in range(21)]
    pts[20] = None
    return {"is_right": side, "hand_pts": pts}

class VeraImporterTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.images = self.root / "images"
        self.images.mkdir()
        for n in range(1, 4):
            Image.new("RGB", (640, 480), (n * 25, 50, 70)).save(self.images / f"clip_A_{n:06}.jpg")
        self.ann = self.root / "vera_hand_gt.json"
        self.ann.write_text(json.dumps({
            "clip_A_000001.jpg": [hand()],
            "clip_A_000002.jpg": [],
        }))

    def tearDown(self):
        self.tmp.cleanup()

    def prepare_fixture(self, annotations=None, images=None, output=None, **kwargs):
        annotations = annotations or self.ann
        images = images or self.images
        if output is None:
            output = self.root / "out"
        payload = json.loads(annotations.read_text(encoding="utf-8"))
        defaults = {
            "expected_frame_count": len(payload),
            "expected_hand_count": sum(len(hands) for hands in payload.values()),
            "expected_empty_frame_count": sum(1 for hands in payload.values() if not hands),
        }
        for key, value in defaults.items():
            kwargs.setdefault(key, value)
        return prepare(annotations, images, output, **kwargs)

    def test_import_crop_and_no_hand_sidecar(self):
        out = self.root / "out"
        m = self.prepare_fixture(self.ann, self.images, out, expected_videos=1)
        self.assertEqual(m["source_hand_count"], 1)
        self.assertEqual(m["empty_frame_count"], 1)
        self.assertEqual(m["visibility_semantics"], "unstratified_annotated_points")
        self.assertEqual(m["source_video_ids"], ["clip_A"])
        self.assertEqual(m["source_frame_count"], 2)
        self.assertEqual(m["expected_frame_count"], 2)
        self.assertEqual(m["source_hand_count"], 1)
        self.assertEqual(m["expected_hand_count"], 1)
        self.assertEqual(m["expected_empty_frame_count"], 1)
        self.assertEqual(m["source_annotations"]["file_name"], "vera_hand_gt.json")
        self.assertEqual(
            m["source_annotations"]["sha256"],
            hashlib.sha256(self.ann.read_bytes()).hexdigest(),
        )
        self.assertIn("GibranBenitez/VERA-Hand", m["source_annotations"]["source_url"])
        s = m["samples"][0]
        self.assertEqual(s["hand_side"], "right")
        self.assertAlmostEqual(s["hand_size_px"], ((48.0 ** 2 + 16.0 ** 2) ** 0.5))
        self.assertEqual(s["hand_size_source"], "wrist_to_middle_mcp")
        self.assertEqual(s["crop_side_px"], s["bbox_xyxy_pixels"][2] - s["bbox_xyxy_pixels"][0])
        self.assertEqual(len(s["keypoints"]), 21)
        self.assertEqual(s["keypoints"][20], [0.0, 0.0, 0])
        self.assertTrue((out / s["image"]).is_file())
        e = json.loads((out / "vera_hand_empty_frames.json").read_text())
        self.assertEqual(e["empty_frame_names"], ["clip_A_000002.jpg"])

    def test_held_out_video_count_is_enforced(self):
        with self.assertRaisesRegex(ValueError, "held-out test videos"):
            self.prepare_fixture(self.ann, self.images, self.root / "out")

    def test_official_source_frame_inventory_is_enforced(self):
        with self.assertRaisesRegex(ValueError, "Expected 3 source frames"):
            self.prepare_fixture(
                self.ann, self.images, self.root / "out",
                expected_videos=1, expected_frame_count=3,
            )

    def test_official_source_hand_and_empty_frame_counts_are_enforced(self):
        with self.assertRaisesRegex(ValueError, "Expected 2 hand annotations"):
            self.prepare_fixture(
                self.ann, self.images, self.root / "out",
                expected_videos=1, expected_hand_count=2,
            )
        with self.assertRaisesRegex(ValueError, "Expected 2 empty frames"):
            self.prepare_fixture(
                self.ann, self.images, self.root / "out",
                expected_videos=1, expected_empty_frame_count=2,
            )

    def test_output_is_not_overwritten(self):
        out = self.root / "out"
        out.mkdir()
        (out / "keep.txt").write_text("keep")
        with self.assertRaises(FileExistsError):
            self.prepare_fixture(self.ann, self.images, out, expected_videos=1)

    def test_smoke_subset_is_marked(self):
        self.ann.write_text(json.dumps({
            "clip_A_000001.jpg": [hand(0)],
            "clip_A_000002.jpg": [hand(1, 120)],
            "clip_A_000003.jpg": [],
        }))
        m = self.prepare_fixture(self.ann, self.images, self.root / "out", expected_videos=1, max_samples=1)
        self.assertTrue(m["smoke_only"])
        self.assertEqual(m["source_hand_count"], 2)

    def test_malformed_points_and_paths_fail_closed(self):
        bad = hand()
        bad["hand_pts"][0] = [True, 1]
        self.ann.write_text(json.dumps({"clip_A_000001.jpg": [bad]}))
        with self.assertRaises(RuntimeError):
            self.prepare_fixture(self.ann, self.images, self.root / "out", expected_videos=1)
        with self.assertRaises(ValueError):
            parse_frame_name("../clip_A_000001.jpg")

    def test_handedness_must_be_json_integer_not_float(self):
        bad = hand()
        bad["is_right"] = 1.0
        with self.assertRaisesRegex(ValueError, "is_right must be integer"):
            parse_hand(bad, "clip_A_000001.jpg")

    def test_exact_duplicate_source_frames_are_preserved(self):
        first = self.images / "clip_A_000001.jpg"
        second = self.images / "clip_A_000002.jpg"
        second.write_bytes(first.read_bytes())
        self.ann.write_text(json.dumps({
            "clip_A_000001.jpg": [hand()],
            "clip_A_000002.jpg": [hand()],
        }))
        manifest = self.prepare_fixture(
            self.ann, self.images, self.root / "out",
            expected_videos=1, min_samples=2,
        )
        self.assertEqual(manifest["prepared_hand_count"], 2)
        self.assertEqual(manifest["source_hand_count"], 2)
        self.assertEqual(manifest["retention_rate"], 1.0)
        self.assertTrue(manifest["allow_duplicate_image_content"])
        self.assertEqual(manifest["duplicate_crop_content_count"], 1)
        self.assertEqual(len(manifest["samples"]), 2)
        self.assertNotEqual(manifest["samples"][0]["image"], manifest["samples"][1]["image"])
        self.assertEqual(
            manifest["samples"][0]["image_sha256"],
            manifest["samples"][1]["image_sha256"],
        )

    def test_low_crop_retention_fails_closed_and_cleans_partial_output(self):
        bad = hand()
        bad["is_right"] = 1.0
        self.ann.write_text(json.dumps({
            "clip_A_000001.jpg": [hand()],
            "clip_A_000002.jpg": [bad],
        }))
        out = self.root / "out"
        with self.assertRaisesRegex(RuntimeError, "minimum retention"):
            self.prepare_fixture(
                self.ann, self.images, out, expected_videos=1,
                min_samples=1, min_retention_rate=0.90,
            )
        self.assertFalse(out.exists())

    def test_hand_size_uses_wrist_to_middle_mcp_and_side_fallbacks(self):
        points = hand()["hand_pts"]
        expected = ((48.0 ** 2 + 16.0 ** 2) ** 0.5)
        self.assertAlmostEqual(hand_size_from_points(points), expected)
        missing = [None] * 21
        local, source = resolve_hand_size(
            missing, "clip_A", 1, {("clip_A", 1): 45.0}, {1: 40.0}
        )
        self.assertEqual((local, source), (45.0, "video_side_mean_fallback"))
        global_value, source = resolve_hand_size(
            missing, "clip_B", 1, {}, {1: 40.0}
        )
        self.assertEqual((global_value, source), (40.0, "global_side_mean_fallback"))
        unavailable, source = resolve_hand_size(missing, "clip_C", 0, {}, {1: 40.0})
        self.assertIsNone(unavailable)
        self.assertEqual(source, "unavailable")

    def test_hand_size_fallback_means_are_split_by_video_and_side(self):
        frames = [
            ("clip_A_000001.jpg", "clip_A", 1, [hand(1)]),
            ("clip_A_000002.jpg", "clip_A", 2, [hand(0, 40)]),
            ("clip_B_000001.jpg", "clip_B", 1, [hand(1, 80)]),
        ]
        per_video, global_means = build_hand_size_fallbacks(frames)
        self.assertIn(("clip_A", 1), per_video)
        self.assertIn(("clip_A", 0), per_video)
        self.assertIn(("clip_B", 1), per_video)
        self.assertIn(0, global_means)
        self.assertIn(1, global_means)

if __name__ == "__main__":
    unittest.main()
