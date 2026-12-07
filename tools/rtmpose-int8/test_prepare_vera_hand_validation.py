from __future__ import annotations
import json
import tempfile
import unittest
from pathlib import Path
from PIL import Image
from prepare_vera_hand_validation import prepare, parse_frame_name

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

    def test_import_crop_and_no_hand_sidecar(self):
        out = self.root / "out"
        m = prepare(self.ann, self.images, out, expected_videos=1)
        self.assertEqual(m["source_hand_count"], 1)
        self.assertEqual(m["empty_frame_count"], 1)
        self.assertEqual(m["visibility_semantics"], "unstratified_annotated_points")
        s = m["samples"][0]
        self.assertEqual(s["hand_side"], "right")
        self.assertEqual(len(s["keypoints"]), 21)
        self.assertEqual(s["keypoints"][20], [0.0, 0.0, 0])
        self.assertTrue((out / s["image"]).is_file())
        e = json.loads((out / "vera_hand_empty_frames.json").read_text())
        self.assertEqual(e["empty_frame_names"], ["clip_A_000002.jpg"])

    def test_held_out_video_count_is_enforced(self):
        with self.assertRaisesRegex(ValueError, "held-out test videos"):
            prepare(self.ann, self.images, self.root / "out")

    def test_output_is_not_overwritten(self):
        out = self.root / "out"
        out.mkdir()
        (out / "keep.txt").write_text("keep")
        with self.assertRaises(FileExistsError):
            prepare(self.ann, self.images, out, expected_videos=1)

    def test_smoke_subset_is_marked(self):
        self.ann.write_text(json.dumps({
            "clip_A_000001.jpg": [hand(0)],
            "clip_A_000002.jpg": [hand(1, 120)],
            "clip_A_000003.jpg": [],
        }))
        m = prepare(self.ann, self.images, self.root / "out", expected_videos=1, max_samples=1)
        self.assertTrue(m["smoke_only"])
        self.assertEqual(m["source_hand_count"], 2)

    def test_malformed_points_and_paths_fail_closed(self):
        bad = hand()
        bad["hand_pts"][0] = [True, 1]
        self.ann.write_text(json.dumps({"clip_A_000001.jpg": [bad]}))
        with self.assertRaises(RuntimeError):
            prepare(self.ann, self.images, self.root / "out", expected_videos=1)
        with self.assertRaises(ValueError):
            parse_frame_name("../clip_A_000001.jpg")

    def test_handedness_must_be_json_integer_not_float(self):
        bad = hand()
        bad["is_right"] = 1.0
        self.ann.write_text(json.dumps({"clip_A_000001.jpg": [bad]}))
        with self.assertRaisesRegex(RuntimeError, "is_right must be integer"):
            prepare(self.ann, self.images, self.root / "out", expected_videos=1)

if __name__ == "__main__":
    unittest.main()
