import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

try:  # present in the quantizer environment; skipped where LiteRT is not installed
    import flatbuffers
    from ai_edge_litert import schema_py_generated as litert_schema
    HAVE_LITERT_SCHEMA = True
except Exception:  # pragma: no cover
    HAVE_LITERT_SCHEMA = False

import prepare_openimages_palm_frames as frames_tool
import quantize_palm_detector_litert_ptq as palm


def boxes_scores(n=palm.EXPECTED_ANCHORS):
    return np.zeros((n, palm.BOX_VALUES), dtype=np.float32), np.full((n, 1), -10.0, dtype=np.float32)


def write_review_for_manifest(root: Path, manifest: dict, decisions: dict[str, str] | None = None) -> Path:
    manifest_path = root / palm.NEGATIVE_FRAMES_MANIFEST_NAME
    review_path = root / palm.NEGATIVE_REVIEW_MANIFEST_NAME
    default_decisions = decisions or {
        frame["source_image_id"]: "no_hand_visible" for frame in manifest["frames"]
    }
    review = {
        "format": "NextVRera Palm negative-candidate visual review",
        "version": 1,
        "status": "complete",
        "reviewer": "Unit Test Reviewer",
        "reviewed_at_utc": "2026-12-06T12:00:00Z",
        "method": "human_visual_inspection",
        "candidate_manifest_sha256": hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
        "frame_decisions": [
            {
                "source_image_id": frame["source_image_id"],
                "file": frame["file"],
                "sha256": frame["sha256"],
                "decision": default_decisions[frame["source_image_id"]],
            }
            for frame in manifest["frames"]
        ],
    }
    review_path.write_text(json.dumps(review), encoding="utf-8")
    return review_path


class LetterboxTests(unittest.TestCase):
    def test_wide_image_is_centered_vertically_with_floor_content_size(self):
        g = frames_tool.letterbox_geometry(400, 200)
        self.assertEqual((g["content_width"], g["content_height"]), (256, 128))
        self.assertEqual((g["pad_left"], g["pad_top"]), (0, 64))

    def test_tall_image_and_odd_sizes(self):
        g = frames_tool.letterbox_geometry(100, 301)
        self.assertEqual(g["content_height"], 256)
        self.assertEqual(g["content_width"], 85)  # floor(100 * 256/301)
        self.assertEqual(g["pad_left"], (256 - 85) // 2)
        self.assertEqual(g["pad_top"], 0)

    def test_rejects_empty_dimensions(self):
        with self.assertRaises(ValueError):
            frames_tool.letterbox_geometry(0, 10)

    def test_canvas_has_black_padding_and_image_in_the_middle(self):
        image = Image.new("RGB", (400, 200), (200, 100, 50))
        canvas, g = frames_tool.letterbox_image(image)
        self.assertEqual(canvas.size, (256, 256))
        self.assertEqual(canvas.getpixel((128, 10)), (0, 0, 0))
        self.assertEqual(canvas.getpixel((128, 250)), (0, 0, 0))
        self.assertEqual(canvas.getpixel((128, 128)), (200, 100, 50))


class PrepareFramesTests(unittest.TestCase):
    def make_source(self, root: Path, split="train", ids=("a1", "b2"), write_images=True):
        images = root / "images"
        images.mkdir()
        if write_images:
            for i, image_id in enumerate(ids):
                Image.new("RGB", (300 + i, 200), (10 * i, 20, 30)).save(images / f"{image_id}.jpg")
        manifest = root / "crops" / frames_tool.CROP_MANIFEST_NAME
        manifest.parent.mkdir()
        samples = [{"source_image_id": i} for i in ids] + [{"source_image_id": ids[0]}]  # duplicate id
        manifest.write_text(json.dumps({"split": split, "samples": samples}), encoding="utf-8")
        return manifest, images

    def test_builds_one_frame_per_unique_source_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest, images = self.make_source(root)
            result = frames_tool.prepare_frames(manifest, images, root / "out")
            self.assertEqual(result["frame_count"], 2)
            self.assertEqual(result["split"], "train")
            for name in ("a1.png", "b2.png", frames_tool.FRAMES_MANIFEST_NAME):
                self.assertTrue((root / "out" / name).is_file())
            self.assertEqual(Image.open(root / "out" / "a1.png").size, (256, 256))

    def test_missing_source_image_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest, images = self.make_source(root, write_images=False)
            with self.assertRaises(FileNotFoundError):
                frames_tool.prepare_frames(manifest, images, root / "out")

    def test_unexpected_split_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest, images = self.make_source(root, split="bogus")
            with self.assertRaises(ValueError):
                frames_tool.prepare_frames(manifest, images, root / "out")


class QuantizationMathTests(unittest.TestCase):
    DETAIL = {"name": "t", "dtype": np.int8, "quantization_parameters": {"scales": [0.5], "zero_points": [-3]}}

    def test_affine_zero_point_must_be_an_integer_inside_dtype_range(self):
        for zero_point in (True, 1.5, 200):
            with self.subTest(zero_point=zero_point):
                detail = {
                    **self.DETAIL,
                    "quantization_parameters": {"scales": [0.5], "zero_points": [zero_point]},
                }
                with self.assertRaisesRegex(RuntimeError, "zero-point"):
                    palm.affine_params(detail)

    def test_affine_scale_rejects_boolean_and_non_finite_values(self):
        for scale in (True, float("nan"), float("inf"), 0.0, -0.5):
            with self.subTest(scale=scale):
                detail = {
                    **self.DETAIL,
                    "quantization_parameters": {"scales": [scale], "zero_points": [-3]},
                }
                with self.assertRaises(RuntimeError):
                    palm.affine_params(detail)

    def test_sigmoid_is_clipped_and_monotonic(self):
        p = palm.sigmoid_clipped(np.array([-1000.0, -100.0, 0.0, 100.0, 1000.0]))
        self.assertAlmostEqual(float(p[2]), 0.5)
        self.assertEqual(float(p[0]), float(p[1]))   # clipped at -100
        self.assertEqual(float(p[3]), float(p[4]))   # clipped at +100
        self.assertTrue(np.all(np.isfinite(p)))
        self.assertTrue(np.all(np.diff(p) >= 0.0))

    def test_input_quantize_dequantize_round_trip(self):
        x = np.array([[-1.0, 0.0, 1.0, 1000.0]], dtype=np.float32)
        q = palm.quantize_input(x, self.DETAIL)
        self.assertEqual(q.dtype, np.int8)
        self.assertEqual(q.tolist(), [[-5, -3, -1, 127]])  # last value saturates
        back = palm.dequantize_output(q, self.DETAIL)
        np.testing.assert_allclose(back[0, :3], [-1.0, 0.0, 1.0])

    def test_non_affine_or_wrong_dtype_is_rejected(self):
        bad_scale = {**self.DETAIL, "quantization_parameters": {"scales": [0.5, 0.25], "zero_points": [0, 0]}}
        with self.assertRaises(RuntimeError):
            palm.quantize_input(np.zeros(1, np.float32), bad_scale)
        with self.assertRaises(RuntimeError):
            palm.dequantize_output(np.zeros(1, np.int16), {**self.DETAIL, "dtype": np.int16})

    def test_outputs_are_classified_by_last_dimension(self):
        a = {"name": "x", "shape": [1, palm.EXPECTED_ANCHORS, 1]}
        b = {"name": "y", "shape": [1, palm.EXPECTED_ANCHORS, palm.BOX_VALUES]}
        boxes, scores = palm.classify_outputs([a, b])
        self.assertIs(boxes, b)
        self.assertIs(scores, a)
        with self.assertRaises(RuntimeError):
            palm.classify_outputs([a, {"name": "z", "shape": [1, 100, 18]}])

    def test_output_classifier_rejects_wrong_rank_and_extra_dimensions(self):
        valid_scores = {"name": "scores", "shape": [1, palm.EXPECTED_ANCHORS, 1]}
        wrong_rank_boxes = {
            "name": "boxes",
            "shape": [1, palm.EXPECTED_ANCHORS, palm.BOX_VALUES, 1],
        }
        with self.assertRaisesRegex(RuntimeError, "exactly"):
            palm.classify_outputs([valid_scores, wrong_rank_boxes])

        wrong_rank_scores = {"name": "scores", "shape": [1, palm.EXPECTED_ANCHORS, 1, 1]}
        valid_boxes = {
            "name": "boxes",
            "shape": [1, palm.EXPECTED_ANCHORS, palm.BOX_VALUES],
        }
        with self.assertRaisesRegex(RuntimeError, "exactly"):
            palm.classify_outputs([valid_boxes, wrong_rank_scores])


class ParityMetricTests(unittest.TestCase):
    def frame(self, delta_center=0.0, score_delta=0.0, int8_logit=None, top_k=8, delta_size=0.0, delta_keypoint=0.0):
        fp_boxes, fp_scores = boxes_scores()
        q_boxes, q_scores = fp_boxes.copy(), fp_scores.copy()
        fp_scores[100] = 5.0   # strong detection at anchor 100
        q_scores[100] = int8_logit if int8_logit is not None else 5.0 + score_delta
        q_boxes[100, 0] += delta_center
        q_boxes[100, 2] += delta_size
        q_boxes[100, 4:18:2] += delta_keypoint
        return palm.frame_metrics(fp_boxes, fp_scores, q_boxes, q_scores, top_k, 0.5)

    def test_identical_outputs_have_zero_drift_and_full_retention(self):
        f = self.frame()
        self.assertTrue(f["fp32_detection"])
        self.assertEqual(len(f["anchors"]), 1)
        a = f["anchors"][0]
        self.assertEqual(a["anchor"], 100)
        self.assertEqual((a["score_drift"], a["center_drift"], a["size_drift"]), (0.0, 0.0, 0.0))
        self.assertTrue(a["retained"])

    def test_center_drift_and_lost_detection_are_measured(self):
        f = self.frame(delta_center=3.0, int8_logit=-5.0)
        a = f["anchors"][0]
        self.assertAlmostEqual(a["center_drift"], 3.0)
        self.assertFalse(a["retained"])
        self.assertGreater(a["score_drift"], 0.9)

    def test_frame_without_fp32_detection_has_no_compared_anchors(self):
        fp_boxes, fp_scores = boxes_scores()
        f = palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, fp_scores, 8, 0.5)
        self.assertFalse(f["fp32_detection"])
        self.assertEqual(f["anchors"], [])

    def test_false_alarm_uses_the_configured_decision_threshold(self):
        fp_boxes, fp_scores = boxes_scores()
        q_scores = fp_scores.copy()
        q_scores[7] = 4.0  # sigmoid(4) is above 0.95 but below 0.99
        below = palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.95)
        above = palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.99)
        self.assertTrue(below["int8_false_alarm"])
        self.assertFalse(above["int8_false_alarm"])

    def test_mismatched_anchor_counts_fail_closed(self):
        b, s = boxes_scores(10)
        b2, s2 = boxes_scores(11)
        with self.assertRaises(ValueError):
            palm.frame_metrics(b, s, b2, s2, 8, 0.5)

    def test_non_finite_scores_or_boxes_fail_closed(self):
        fp_boxes, fp_scores = boxes_scores()
        cases = []
        bad = fp_boxes.copy()
        bad[100, 0] = float("nan")
        cases.append((bad, fp_scores, fp_boxes, fp_scores))
        bad = fp_boxes.copy()
        bad[100, 0] = float("inf")
        cases.append((fp_boxes, fp_scores, bad, fp_scores))
        bad = fp_scores.copy()
        bad[100, 0] = float("nan")
        cases.append((fp_boxes, bad, fp_boxes, fp_scores))
        bad = fp_scores.copy()
        bad[100, 0] = float("-inf")
        cases.append((fp_boxes, fp_scores, fp_boxes, bad))
        for index, values in enumerate(cases):
            with self.subTest(case=index):
                with self.assertRaisesRegex(ValueError, "non-finite"):
                    palm.frame_metrics(*values, 8, 0.5)

    def test_aggregate_and_gate_rejects_non_finite_metrics(self):
        aggregate = palm.aggregate_detector_parity([self.frame() for _ in range(25)], 0.5)
        aggregate["keypoint_drift_mean"] = float("nan")
        errors = palm.detector_gate_errors(aggregate, palm.DEFAULT_THRESHOLDS)
        self.assertTrue(any("non-finite" in error for error in errors))

    def test_aggregate_and_gate(self):
        good = [self.frame() for _ in range(25)]
        agg = palm.aggregate_detector_parity(good, 0.5)
        self.assertEqual(agg["frames_with_fp32_detection"], 25)
        self.assertEqual(agg["same_anchor_retention_percent"], 100.0)
        self.assertEqual(palm.detector_gate_errors(agg, palm.DEFAULT_THRESHOLDS), [])

        drifting = palm.aggregate_detector_parity([self.frame(delta_center=10.0) for _ in range(25)], 0.5)
        errors = palm.detector_gate_errors(drifting, palm.DEFAULT_THRESHOLDS)
        self.assertTrue(any("box-center" in e for e in errors))

        size_drifting = palm.aggregate_detector_parity(
            [self.frame(delta_size=3.0) for _ in range(25)], 0.5
        )
        size_errors = palm.detector_gate_errors(size_drifting, palm.DEFAULT_THRESHOLDS)
        self.assertTrue(any("box-size drift" in e for e in size_errors))

        keypoint_drifting = palm.aggregate_detector_parity(
            [self.frame(delta_keypoint=3.0) for _ in range(25)], 0.5
        )
        keypoint_errors = palm.detector_gate_errors(keypoint_drifting, palm.DEFAULT_THRESHOLDS)
        self.assertTrue(any("detector-keypoint drift" in e for e in keypoint_errors))

        lost = palm.aggregate_detector_parity([self.frame(int8_logit=-5.0) for _ in range(25)], 0.5)
        self.assertTrue(any("frame-level recall" in e for e in palm.detector_gate_errors(lost, palm.DEFAULT_THRESHOLDS)))
        # Same-anchor retention is reported, no longer a gate.
        self.assertEqual(lost["same_anchor_retention_percent"], 0.0)

    def test_frame_level_recall_and_extra_detections(self):
        kept = self.frame()                      # FP32 and INT8 both fire
        lost = self.frame(int8_logit=-5.0)       # FP32 fires, INT8 does not
        fp_boxes, fp_scores = boxes_scores()
        q_scores = fp_scores.copy()
        q_scores[9] = 8.0                        # INT8-only detection
        extra = palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.5)
        agg = palm.aggregate_detector_parity([kept, lost, extra], 0.5)
        self.assertEqual(agg["frames_fp32_at_or_above_threshold"], 2)
        self.assertEqual(agg["frame_recall_percent"], 50.0)
        self.assertEqual(agg["frames_int8_only_above_threshold"], 1)
        self.assertNotIn("frame_recall_percent", palm.aggregate_detector_parity([kept]))

    def test_logit_stats_and_output_quantization_info(self):
        stats = palm.score_logit_stats(np.array([-100.0, -20.0, 0.0, 20.0, 5.0]))
        self.assertEqual((stats["min"], stats["max"]), (-100.0, 20.0))
        self.assertAlmostEqual(stats["fraction_abs_above_16"], 3 / 5)
        info = palm.output_quantization_info(
            {"name": "s", "dtype": np.int8, "quantization_parameters": {"scales": [0.5], "zero_points": [0]}}
        )
        self.assertEqual((info["representable_min"], info["representable_max"]), (-64.0, 63.5))

    def test_logit_error_stats_measure_bias_and_slope(self):
        anchors = [
            {"anchor": i, "fp32_logit": float(f), "int8_logit": 0.5 * float(f) - 1.0}
            for i, f in enumerate([4.0, 6.0, 8.0, 10.0])
        ]
        stats = palm.logit_error_stats(anchors)
        self.assertAlmostEqual(stats["fit_slope"], 0.5)
        self.assertAlmostEqual(stats["fit_intercept"], -1.0)
        self.assertAlmostEqual(stats["correlation"], 1.0)
        self.assertLess(stats["error_mean"], 0.0)
        self.assertEqual(stats["fraction_below_minus_2"], 1.0)
        self.assertEqual(stats["worst"][0]["anchor"], 3)
        self.assertIsNone(palm.logit_error_stats([]))

    def test_anchor_metrics_carry_both_logits(self):
        f = self.frame(int8_logit=1.5)
        self.assertEqual((f["anchors"][0]["fp32_logit"], f["anchors"][0]["int8_logit"]), (5.0, 1.5))

    def test_threshold_sweep_uses_fp32_decisions_as_truth(self):
        kept, lost = self.frame(), self.frame(int8_logit=1.0)   # INT8 prob about 0.73
        fp_boxes, fp_scores = boxes_scores()
        q_scores = fp_scores.copy()
        q_scores[3] = 4.0                                        # INT8-only detection, prob about 0.98
        extra = palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.95)
        rows = {r["int8_threshold"]: r for r in palm.int8_threshold_sweep([kept, lost, extra], 0.95)}
        self.assertEqual(rows[0.95]["frame_recall_percent"], 50.0)      # only `kept` stays above 0.95
        self.assertEqual(rows[0.5]["frame_recall_percent"], 100.0)      # a lower INT8 threshold recovers `lost`
        self.assertEqual(rows[0.95]["int8_only_frames"], 1)
        self.assertEqual(rows[0.99]["int8_only_frames"], 0)

    def test_too_few_detection_frames_cannot_pass(self):
        agg = palm.aggregate_detector_parity([self.frame() for _ in range(3)])
        errors = palm.detector_gate_errors(agg, palm.DEFAULT_THRESHOLDS)
        self.assertEqual(len(errors), 1)
        self.assertIn("at least", errors[0])


class QualityThresholdValidationTests(unittest.TestCase):
    def test_default_thresholds_are_valid(self):
        palm.validate_quality_thresholds(dict(palm.DEFAULT_THRESHOLDS))

    def test_invalid_thresholds_are_rejected(self):
        invalid = (
            ("min_detection_frames", 0),
            ("min_detection_frames", True),
            ("min_frame_recall_percent", float("nan")),
            ("min_frame_recall_percent", 101.0),
            ("max_score_drift_mean", float("inf")),
            ("max_score_drift_p95", -0.01),
            ("max_center_drift_mean", float("nan")),
            ("max_center_drift_p95", -0.01),
            ("max_size_drift_mean", float("inf")),
            ("max_size_drift_p95", -1.0),
            ("max_keypoint_drift_mean", float("nan")),
            ("max_keypoint_drift_p95", -1.0),
        )
        for name, value in invalid:
            thresholds = dict(palm.DEFAULT_THRESHOLDS)
            thresholds[name] = value
            with self.subTest(name=name, value=value):
                with self.assertRaises(ValueError):
                    palm.validate_quality_thresholds(thresholds)


class NegativeVisualReviewTests(unittest.TestCase):
    def make_review_case(self, root: Path):
        frames = [
            {"source_image_id": "candidate-a", "file": "candidate-a.png", "sha256": "a" * 64},
            {"source_image_id": "candidate-b", "file": "candidate-b.png", "sha256": "b" * 64},
            {"source_image_id": "candidate-c", "file": "candidate-c.png", "sha256": "c" * 64},
        ]
        manifest_path = root / palm.NEGATIVE_FRAMES_MANIFEST_NAME
        manifest_path.write_text(json.dumps({"frames": frames}), encoding="utf-8")
        review_path = root / palm.NEGATIVE_REVIEW_MANIFEST_NAME
        review = {
            "format": "NextVRera Palm negative-candidate visual review",
            "version": 1,
            "status": "complete",
            "reviewer": "Visual reviewer",
            "reviewed_at_utc": "2026-12-06T18:00:00Z",
            "method": "human_visual_inspection",
            "candidate_manifest_sha256": hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
            "frame_decisions": [
                {**frame, "decision": decision}
                for frame, decision in zip(frames, ("no_hand_visible", "hand_visible", "uncertain"))
            ],
        }
        review_path.write_text(json.dumps(review), encoding="utf-8")
        return frames, review_path, review

    def test_only_no_hand_visible_frames_are_approved(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            frames, _, _ = self.make_review_case(root)
            result = palm.read_negative_visual_review(root, frames)
            self.assertEqual(result["approved_source_image_ids"], ["candidate-a"])
            self.assertEqual(result["summary"]["candidate_frame_count"], 3)
            self.assertEqual(result["summary"]["confirmed_no_hand_visible_count"], 1)
            self.assertEqual(result["summary"]["hand_visible_count"], 1)
            self.assertEqual(result["summary"]["uncertain_count"], 1)

    def test_visual_review_rejects_pending_incomplete_invalid_and_stale_reviews(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            frames, review_path, original = self.make_review_case(root)
            mutations = (
                ("pending template", lambda item: item.update(status="pending")),
                ("missing reviewer", lambda item: item.update(reviewer=" ")),
                ("missing timestamp", lambda item: item.update(reviewed_at_utc="")),
                ("timestamp without timezone", lambda item: item.update(reviewed_at_utc="2026-12-06T18:00:00")),
                ("non-UTC timezone", lambda item: item.update(reviewed_at_utc="2026-12-06T18:00:00+02:00")),
                ("wrong method", lambda item: item.update(method="model_prediction")),
                ("wrong format", lambda item: item.update(format="other")),
                ("duplicate frame ID", lambda item: item["frame_decisions"].append(dict(item["frame_decisions"][0]))),
                ("unknown frame ID", lambda item: item["frame_decisions"][0].update(source_image_id="unknown")),
                ("invalid decision", lambda item: item["frame_decisions"][0].update(decision="probably_clear")),
                ("non-string decision", lambda item: item["frame_decisions"][0].update(decision=["no_hand_visible"])),
                ("wrong image hash", lambda item: item["frame_decisions"][0].update(sha256="0" * 64)),
                ("wrong manifest digest", lambda item: item.update(candidate_manifest_sha256="0" * 64)),
                ("missing decision", lambda item: item["frame_decisions"].pop()),
            )
            for name, mutate in mutations:
                with self.subTest(case=name):
                    candidate = json.loads(json.dumps(original))
                    mutate(candidate)
                    review_path.write_text(json.dumps(candidate), encoding="utf-8")
                    with self.assertRaises(ValueError):
                        palm.read_negative_visual_review(root, frames)

    def test_visual_review_digest_changes_when_candidate_manifest_changes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            frames, _, _ = self.make_review_case(root)
            manifest_path = root / palm.NEGATIVE_FRAMES_MANIFEST_NAME
            manifest_path.write_text(manifest_path.read_text() + " ", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "manifest SHA-256"):
                palm.read_negative_visual_review(root, frames)


class NegativeMetricsTests(unittest.TestCase):
    def test_negative_frame_metrics_detects_false_alarm_and_counts_anchors(self):
        fp32 = np.array([[-10.0, -9.0]], dtype=np.float32)
        int8 = np.array([[-10.0, 5.0, 2.9]], dtype=np.float32)
        metrics = palm.negative_frame_metrics(fp32, int8, 0.95)
        self.assertFalse(metrics["fp32_false_positive"])
        self.assertTrue(metrics["int8_false_positive"])
        self.assertTrue(metrics["int8_only_false_positive"])
        self.assertEqual(metrics["int8_anchors_above_threshold"], 1)

    def test_negative_frame_metrics_rejects_non_finite_model_output(self):
        with self.assertRaisesRegex(ValueError, "non-finite"):
            palm.negative_frame_metrics(np.array([0.0]), np.array([float("nan")]), 0.95)

    def test_wilson_interval_handles_zero_and_all_false_positives(self):
        low, high = palm.wilson_interval_percent(0, 128)
        self.assertEqual(low, 0.0)
        self.assertGreater(high, 0.0)
        low_all, high_all = palm.wilson_interval_percent(128, 128)
        self.assertLess(low_all, 100.0)
        self.assertEqual(high_all, 100.0)
        with self.assertRaises(ValueError):
            palm.wilson_interval_percent(2, 1)

    def test_negative_metrics_aggregate_false_positive_rate_and_sweep(self):
        frames = [
            {"fp32_top_prob": 0.1, "int8_top_prob": 0.2, "int8_only_false_positive": False},
            {"fp32_top_prob": 0.98, "int8_top_prob": 0.96, "int8_only_false_positive": False},
            {"fp32_top_prob": 0.2, "int8_top_prob": 0.99, "int8_only_false_positive": True},
            {"fp32_top_prob": 0.4, "int8_top_prob": 0.7, "int8_only_false_positive": False},
        ]
        result = palm.aggregate_negative_metrics(frames, 0.95)
        self.assertEqual(result["frame_count"], 4)
        self.assertEqual(result["fp32_false_positive_percent"], 25.0)
        self.assertEqual(result["int8_false_positive_percent"], 50.0)
        self.assertEqual(result["int8_only_false_positive_frames"], 1)
        self.assertEqual(result["gate_policy"], "reported_only_no_acceptance_threshold_configured")
        self.assertEqual(len(result["fp32_false_positive_95ci_percent"]), 2)
        self.assertLessEqual(result["int8_false_positive_95ci_percent"][0], 50.0)
        self.assertGreaterEqual(result["int8_false_positive_95ci_percent"][1], 50.0)
        self.assertIn(0.7, [row["threshold"] for row in result["threshold_sweep"]])

    def test_negative_manifest_requires_explicit_human_verified_absence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / palm.NEGATIVE_FRAMES_MANIFEST_NAME
            payload = b"verified-negative-png"
            (root / "n1.png").write_bytes(payload)
            base = {
                "format": "NextVRera Open Images human-verified negative palm-detector frames",
                "version": 1,
                "split": "validation",
                "input_size": palm.INPUT_SIZE,
                "preprocessing": "RGB letterbox 256x256",
                "source_image_ids": ["n1"],
                "frame_count": 1,
                "negative_evidence": {
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "confidence": 0,
                    "accepted_sources": ["verification"],
                    "annotation_semantics": (
                        "explicit human-verified image-level confidence=0 label; not a pixel-level guarantee that no hand is visible"
                    ),
                },
                "source_summary": {
                    "split": "validation",
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "allowed_license": "CC BY 2.0",
                    "input_sha256": {
                        "human_image_labels_csv": "1" * 64,
                        "human_hand_boxes_csv": "2" * 64,
                        "class_descriptions_csv": "3" * 64,
                        "image_metadata_csv": "4" * 64,
                        "positive_hand_manifest": "5" * 64,
                    },
                },
                "frames": [{
                    "source_image_id": "n1",
                    "file": "n1.png",
                    "sha256": hashlib.sha256(payload).hexdigest(),
                    "source_split": "validation",
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "negative_confidence": 0,
                    "negative_sources": ["verification"],
                    "negative_evidence_rows": [{
                        "row_number": 2,
                        "source": "verification",
                        "label_name": "Human hand",
                        "label_mid": "/m/hand",
                        "confidence": 0,
                    }],
                    "license": "CC BY 2.0",
                    "license_canonical": "cc by 2.0",
                    "author": "Test author",
                    "title": "Test image",
                    "original_url": "https://images.example/n1.jpg",
                    "original_landing_url": "https://example.test/n1",
                    "rotation": 0,
                }],
            }
            path.write_text(json.dumps(base), encoding="utf-8")
            review_path = write_review_for_manifest(root, base)
            review_path.unlink()
            with self.assertRaisesRegex(FileNotFoundError, "completed human visual review"):
                palm.read_negative_frames_manifest(root, "validation", {"train1"})
            write_review_for_manifest(root, base)
            filtered = palm.read_negative_frames_manifest(root, "validation", {"train1"})
            self.assertEqual(filtered["frame_count"], 1)
            self.assertEqual(filtered["visual_review"]["confirmed_no_hand_visible_count"], 1)
            self.assertEqual(filtered["visual_review"]["reviewer"], "Unit Test Reviewer")
            (root / "n1.png").write_bytes(b"tampered-negative-frame")
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                palm.read_negative_frames_manifest(root, "validation", {"train1"})
            (root / "n1.png").write_bytes(payload)
            for evidence in (
                {"label_name": "Human hand", "confidence": 1, "accepted_sources": ["verification"]},
                {"label_name": "Human hand", "confidence": 0, "accepted_sources": ["machine"]},
            ):
                bad = dict(base)
                bad["negative_evidence"] = evidence
                path.write_text(json.dumps(bad), encoding="utf-8")
                write_review_for_manifest(root, bad)
                with self.assertRaises(ValueError):
                    palm.read_negative_frames_manifest(root, "validation", set())

    def test_negative_manifest_rejects_missing_or_invalid_per_frame_provenance(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = b"verified-negative-png"
            (root / "n1.png").write_bytes(payload)
            path = root / palm.NEGATIVE_FRAMES_MANIFEST_NAME
            base = {
                "format": "NextVRera Open Images human-verified negative palm-detector frames",
                "version": 1,
                "split": "validation",
                "input_size": palm.INPUT_SIZE,
                "preprocessing": "RGB letterbox 256x256",
                "source_image_ids": ["n1"],
                "frame_count": 1,
                "negative_evidence": {
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "confidence": 0,
                    "accepted_sources": ["verification"],
                    "annotation_semantics": (
                        "explicit human-verified image-level confidence=0 label; not a pixel-level guarantee that no hand is visible"
                    ),
                },
                "source_summary": {
                    "split": "validation",
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "allowed_license": "CC BY 2.0",
                    "input_sha256": {
                        "human_image_labels_csv": "1" * 64,
                        "human_hand_boxes_csv": "2" * 64,
                        "class_descriptions_csv": "3" * 64,
                        "image_metadata_csv": "4" * 64,
                        "positive_hand_manifest": "5" * 64,
                    },
                },
                "frames": [{
                    "source_image_id": "n1",
                    "file": "n1.png",
                    "sha256": hashlib.sha256(payload).hexdigest(),
                    "source_split": "validation",
                    "label_name": "Human hand",
                    "label_mid": "/m/hand",
                    "negative_confidence": 0,
                    "negative_sources": ["verification"],
                    "negative_evidence_rows": [{
                        "row_number": 2,
                        "source": "verification",
                        "label_name": "Human hand",
                        "label_mid": "/m/hand",
                        "confidence": 0,
                    }],
                    "license": "CC BY 2.0",
                    "license_canonical": "cc by 2.0",
                    "author": "Test author",
                    "title": "Test image",
                    "original_url": "https://images.example/n1.jpg",
                    "original_landing_url": "https://example.test/n1",
                    "rotation": 0,
                }],
            }
            mutations = (
                ("missing confidence", lambda frame: frame.pop("negative_confidence")),
                ("positive confidence", lambda frame: frame.update(negative_confidence=1)),
                ("boolean confidence", lambda frame: frame.update(negative_confidence=False)),
                ("missing sources", lambda frame: frame.pop("negative_sources")),
                ("empty sources", lambda frame: frame.update(negative_sources=[])),
                ("missing source CSV rows", lambda frame: frame.pop("negative_evidence_rows")),
                ("empty source CSV rows", lambda frame: frame.update(negative_evidence_rows=[])),
                ("source CSV row says present", lambda frame: frame["negative_evidence_rows"][0].update(confidence=1)),
                ("source CSV row wrong label", lambda frame: frame["negative_evidence_rows"][0].update(label_name="Person")),
                ("source CSV row wrong source", lambda frame: frame["negative_evidence_rows"][0].update(source="machine")),
                ("source CSV row invalid line", lambda frame: frame["negative_evidence_rows"][0].update(row_number=1)),
                ("source CSV row bool line", lambda frame: frame["negative_evidence_rows"][0].update(row_number=True)),
                ("source CSV duplicate line", lambda frame: frame["negative_evidence_rows"].append(dict(frame["negative_evidence_rows"][0]))),
                ("machine source", lambda frame: frame.update(negative_sources=["machine"])),
                ("unlisted source", lambda frame: frame.update(negative_sources=["crowdsource-verification"])),
                ("wrong label", lambda frame: frame.update(label_name="Person")),
                ("wrong label ID", lambda frame: frame.update(label_mid="/m/person")),
                ("wrong split", lambda frame: frame.update(source_split="train")),
                ("nonzero rotation", lambda frame: frame.update(rotation=90)),
                ("boolean rotation", lambda frame: frame.update(rotation=False)),
                ("missing author", lambda frame: frame.pop("author")),
                ("bad attribution URL", lambda frame: frame.update(original_url="file:///tmp/image.jpg")),
                ("wrong license", lambda frame: frame.update(license="CC BY-NC 4.0")),
            )
            for name, mutate in mutations:
                with self.subTest(case=name):
                    candidate = json.loads(json.dumps(base))
                    mutate(candidate["frames"][0])
                    path.write_text(json.dumps(candidate), encoding="utf-8")
                    write_review_for_manifest(root, candidate)
                    with self.assertRaises(ValueError):
                        palm.read_negative_frames_manifest(root, "validation", set())

            candidate = json.loads(json.dumps(base))
            candidate["negative_evidence"]["accepted_sources"] = [
                "verification", "crowdsource-verification"
            ]
            path.write_text(json.dumps(candidate), encoding="utf-8")
            write_review_for_manifest(root, candidate)
            with self.assertRaisesRegex(ValueError, "exactly match"):
                palm.read_negative_frames_manifest(root, "validation", set())

            candidate = json.loads(json.dumps(base))
            candidate["negative_evidence"]["accepted_sources"] = ["verification", "verification"]
            path.write_text(json.dumps(candidate), encoding="utf-8")
            write_review_for_manifest(root, candidate)
            with self.assertRaisesRegex(ValueError, "duplicated"):
                palm.read_negative_frames_manifest(root, "validation", set())

            candidate = json.loads(json.dumps(base))
            candidate["source_summary"]["label_mid"] = "/m/person"
            path.write_text(json.dumps(candidate), encoding="utf-8")
            write_review_for_manifest(root, candidate)
            with self.assertRaisesRegex(ValueError, "source_summary"):
                palm.read_negative_frames_manifest(root, "validation", set())

            candidate = json.loads(json.dumps(base))
            candidate["source_summary"]["input_sha256"]["human_image_labels_csv"] = "not-a-hash"
            path.write_text(json.dumps(candidate), encoding="utf-8")
            write_review_for_manifest(root, candidate)
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                palm.read_negative_frames_manifest(root, "validation", set())

    def test_negative_manifest_must_not_overlap_positive_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / palm.NEGATIVE_FRAMES_MANIFEST_NAME).write_text(json.dumps({
                "format": "NextVRera Open Images human-verified negative palm-detector frames",
                "version": 1,
                "split": "validation", "source_image_ids": ["same"], "frame_count": 1,
                "negative_evidence": {"label_name": "Human hand", "confidence": 0, "accepted_sources": ["verification"]},
                "frames": [{"source_image_id": "same", "file": "same.png", "sha256": "0" * 64}],
            }), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "overlap"):
                palm.read_negative_frames_manifest(root, "validation", {"same"})


class CalibrationAndSamplingTests(unittest.TestCase):
    def test_payload_uses_signature_input_name_and_validates_shape(self):
        details = [{"name": "serving_default_image:0"}]
        frames = [np.zeros(palm.EXPECTED_INPUT, np.float32)] * 3
        payload, mapping = palm.build_calibration_payload({"serving_default": {"inputs": ["image"]}}, details, frames)
        self.assertEqual(mapping["input_name"], "image")
        self.assertEqual(len(payload["serving_default"]), 3)
        with self.assertRaises(ValueError):
            palm.build_calibration_payload({}, details, [np.zeros([1, 3, 256, 256], np.float32)])
        with self.assertRaises(ValueError):
            palm.build_calibration_payload({}, details, [])

    def test_sampling_is_deterministic_and_bounded(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for i in range(20):
                (root / f"f{i:02d}.png").write_bytes(b"x")
            a = palm.sample_frames(root, 5, 7)
            b = palm.sample_frames(root, 5, 7)
            self.assertEqual(a, b)
            self.assertEqual(len(a), 5)
            self.assertEqual(len(palm.sample_frames(root, 99, 7)), 20)

    def test_manifest_split_hash_and_frame_inventory_are_validated(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = b"fixture-png-payload"
            (root / "valid-image.png").write_bytes(payload)
            manifest = {
                "format": "NextVRera Open Images palm-detector frames",
                "version": 1,
                "split": "validation",
                "frame_count": 1,
                "source_image_ids": ["valid-image"],
                "frames": [{
                    "source_image_id": "valid-image",
                    "file": "valid-image.png",
                    "sha256": hashlib.sha256(payload).hexdigest(),
                }],
            }
            manifest_path = root / palm.FRAMES_MANIFEST_NAME
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            with self.assertRaises(ValueError):
                palm.read_frames_manifest(root, "train")
            self.assertEqual(palm.read_frames_manifest(root, "validation")["split"], "validation")
            (root / "untracked.png").write_bytes(b"not-in-manifest")
            with self.assertRaisesRegex(ValueError, "untracked"):
                palm.read_frames_manifest(root, "validation")
            (root / "untracked.png").unlink()
            (root / "valid-image.png").write_bytes(b"tampered")
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                palm.read_frames_manifest(root, "validation")

    def test_manifest_sampling_never_admits_unlisted_png_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            listed, unlisted = root / "listed.png", root / "unlisted.png"
            listed.write_bytes(b"listed")
            unlisted.write_bytes(b"unlisted")
            manifest = {"frames": [{"file": "listed.png"}]}
            self.assertEqual(palm.sample_frames(root, 10, 7, manifest), [listed])


class ScoreClipTests(unittest.TestCase):
    OPS = [
        {"op_name": "CONV_2D", "inputs": [0, 1, 2], "outputs": [10]},
        {"op_name": "RESHAPE", "inputs": [10, 3], "outputs": [11]},
        {"op_name": "CONV_2D", "inputs": [0, 4, 5], "outputs": [12]},
        {"op_name": "RESHAPE", "inputs": [12, 6], "outputs": [13]},
        {"op_name": "CONCATENATION", "inputs": [11, 13], "outputs": [14]},
        {"op_name": "CONV_2D", "inputs": [0, 7, 8], "outputs": [20]},
    ]

    def test_chain_walks_through_shape_ops_to_the_compute_outputs(self):
        self.assertEqual(palm.score_chain_tensor_indices(self.OPS, 14), [10, 11, 12, 13, 14])
        # Constant shape inputs (3, 6) and weights are never included; unrelated chains are excluded.
        self.assertEqual(palm.score_chain_tensor_indices(self.OPS, 20), [20])

    def test_delegate_node_does_not_hide_the_real_producers(self):
        ops = self.OPS + [{"op_name": "DELEGATE", "inputs": [0], "outputs": [10, 11, 12, 13, 14, 20]}]
        self.assertEqual(palm.score_chain_tensor_indices(ops, 14), [10, 11, 12, 13, 14])

    def test_forces_symmetric_ranges_for_negative_only_and_mixed_heads(self):
        cal = {
            "negative_a": {"min": np.array([-193.0]), "max": np.array([-20.0])},
            "negative_b": {"min": np.array([-481.0]), "max": np.array([-71.0])},
            "mixed": {"min": np.array([-3.0]), "max": np.array([5.0])},
        }
        changes = palm.clip_calibrated_ranges(
            cal, {1: "negative_a", 2: "negative_b", 3: "mixed"}, [1, 2, 3], 16.0
        )
        for name in ("negative_a", "negative_b", "mixed"):
            self.assertEqual(float(cal[name]["min"][0]), -16.0)
            self.assertEqual(float(cal[name]["max"][0]), 16.0)
        self.assertEqual([row["status"] for row in changes], ["forced_symmetric_logit_range"] * 3)
        self.assertEqual(changes[0]["before"], [-193.0, -20.0])
        self.assertEqual(changes[1]["after"], [-16.0, 16.0])

    def test_missing_score_chain_calibration_fails_closed(self):
        cal = {"present": {"min": np.array([-2.0]), "max": np.array([2.0])}}
        with self.assertRaisesRegex(RuntimeError, "no calibration range"):
            palm.clip_calibrated_ranges(cal, {1: "present", 2: "missing"}, [1, 2], 16.0)

    def test_malformed_calibration_ranges_fail_closed(self):
        malformed = (
            {"min": np.array([np.nan]), "max": np.array([1.0])},
            {"min": np.array([2.0]), "max": np.array([1.0])},
            {"min": np.array([0.0, 1.0]), "max": np.array([2.0])},
        )
        for entry in malformed:
            with self.subTest(entry=entry):
                with self.assertRaises(RuntimeError):
                    palm.clip_calibrated_ranges({"bad": entry}, {1: "bad"}, [1], 16.0)

    def test_non_positive_or_non_finite_clip_is_rejected(self):
        for clip in (0.0, -1.0, float("nan"), float("inf")):
            with self.subTest(clip=clip):
                with self.assertRaises(ValueError):
                    palm.clip_calibrated_ranges({}, {}, [], clip)

    def test_score_output_quantization_gate_accepts_full_resolution_range(self):
        detail = {
            "dtype": np.int8,
            "quantization_parameters": {"scales": [32.0 / 255.0], "zero_points": [0]},
        }
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertTrue(gate["passed"], gate["errors"])
        self.assertEqual(gate["status"], "PASS")
        self.assertLessEqual(gate["scale"], gate["maximum_step"])

    def test_score_output_quantization_gate_rejects_missing_positive_range(self):
        detail = {
            "dtype": np.int8,
            "quantization_parameters": {"scales": [0.0836963728], "zero_points": [63]},
        }
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertFalse(gate["passed"])
        self.assertTrue(any("positive maximum" in error for error in gate["errors"]))

    def test_score_output_quantization_gate_rejects_coarse_resolution(self):
        detail = {
            "dtype": np.int8,
            "quantization_parameters": {"scales": [0.2], "zero_points": [0]},
        }
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertFalse(gate["passed"])
        self.assertTrue(any("resolution budget" in error for error in gate["errors"]))

    def test_score_output_quantization_gate_rejects_invalid_zero_point(self):
        detail = {
            "dtype": np.int8,
            "quantization_parameters": {"scales": [32.0 / 255.0], "zero_points": [200]},
        }
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertFalse(gate["passed"])
        self.assertTrue(any("zero-point" in error for error in gate["errors"]))

    def test_score_output_quantization_gate_rejects_non_finite_scale(self):
        detail = {
            "dtype": np.int8,
            "quantization_parameters": {"scales": [float("inf")], "zero_points": [0]},
        }
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertFalse(gate["passed"])
        self.assertTrue(any("finite positive" in error for error in gate["errors"]))

    def test_score_output_quantization_gate_rejects_float_output(self):
        detail = {"dtype": np.float32}
        gate = palm.score_output_quantization_gate(detail, 16.0)
        self.assertFalse(gate["passed"])
        self.assertTrue(any("not INT8/UINT8" in error for error in gate["errors"]))


@unittest.skipUnless(HAVE_LITERT_SCHEMA, "ai_edge_litert flatbuffers schema is not installed")
class SignatureInjectionTests(unittest.TestCase):
    @staticmethod
    def write_model(path: Path, with_signature=False):
        def tensor(name, shape):
            item = litert_schema.TensorT()
            item.name = name.encode()
            item.shape = np.array(shape, dtype=np.int32)
            item.type = litert_schema.TensorType.FLOAT32
            item.buffer = 0
            return item

        graph = litert_schema.SubGraphT()
        graph.tensors = [
            tensor("image", [1, 256, 256, 3]),
            tensor("scores_out", [1, palm.EXPECTED_ANCHORS, 1]),
            tensor("boxes_out", [1, palm.EXPECTED_ANCHORS, palm.BOX_VALUES]),
        ]
        graph.inputs = np.array([0], dtype=np.int32)
        graph.outputs = np.array([1, 2], dtype=np.int32)  # scores first, like the toy export
        graph.operators = []
        model = litert_schema.ModelT()
        model.version = 3
        model.operatorCodes = []
        model.buffers = [litert_schema.BufferT()]
        model.subgraphs = [graph]
        if with_signature:
            sig = litert_schema.SignatureDefT()
            sig.signatureKey = b"serving_default"
            sig.subgraphIndex = 0
            sig.inputs = []
            sig.outputs = []
            model.signatureDefs = [sig]
        builder = flatbuffers.Builder(1024)
        builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
        path.write_bytes(bytes(builder.Output()))

    @staticmethod
    def read_model(path: Path):
        return litert_schema.ModelT.InitFromObj(
            litert_schema.Model.GetRootAsModel(bytearray(path.read_bytes()), 0)
        )

    def test_adds_a_named_serving_default_signature(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_model(root / "plain.tflite")
            info = palm.ensure_serving_signature(root / "plain.tflite", root / "signed.tflite")
            self.assertTrue(info["added"])
            model = self.read_model(root / "signed.tflite")
            self.assertEqual(len(model.signatureDefs), 1)
            sig = model.signatureDefs[0]
            self.assertEqual(bytes(sig.signatureKey), b"serving_default")
            self.assertEqual([(bytes(i.name), i.tensorIndex) for i in sig.inputs], [(b"image", 0)])
            self.assertEqual(
                sorted((bytes(o.name), o.tensorIndex) for o in sig.outputs),
                [(b"box_coords", 2), (b"box_scores", 1)],
            )
            # The original file is never modified.
            self.assertFalse(self.read_model(root / "plain.tflite").signatureDefs)

    def test_existing_signatures_are_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_model(root / "signed.tflite", with_signature=True)
            info = palm.ensure_serving_signature(root / "signed.tflite", root / "copy.tflite")
            self.assertFalse(info["added"])
            self.assertEqual(info["path"], root / "signed.tflite")
            self.assertFalse((root / "copy.tflite").exists())


class FrameRecallCriterionTests(unittest.TestCase):
    def frame_with_prob(self, fp_logit, int8_logit):
        fp_boxes, fp_scores = boxes_scores()
        q_scores = fp_scores.copy()
        fp_scores[5], q_scores[5] = fp_logit, int8_logit
        return palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.95)

    def test_one_anchor_flipping_does_not_fail_when_the_frame_still_detects(self):
        # FP32 fires on two overlapping anchors; INT8 keeps one of them above 0.95.
        fp_boxes, fp_scores = boxes_scores()
        q_scores = fp_scores.copy()
        fp_scores[5] = fp_scores[6] = 6.0
        q_scores[5], q_scores[6] = 6.0, 2.5      # anchor 6 falls to p=0.92, below 0.95
        frames = [palm.frame_metrics(fp_boxes, fp_scores, fp_boxes, q_scores, 8, 0.95) for _ in range(25)]
        agg = palm.aggregate_detector_parity(frames, 0.95)
        self.assertEqual(agg["same_anchor_retention_percent"], 50.0)   # reported
        self.assertEqual(agg["frame_recall_percent"], 100.0)            # gated
        self.assertEqual(palm.detector_gate_errors(agg, palm.DEFAULT_THRESHOLDS), [])

    def test_a_frame_that_loses_its_hand_fails_the_recall_gate(self):
        frames = [self.frame_with_prob(6.0, 6.0) for _ in range(20)] + [self.frame_with_prob(6.0, 0.0) for _ in range(5)]
        agg = palm.aggregate_detector_parity(frames, 0.95)
        self.assertEqual(agg["frame_recall_percent"], 80.0)
        errors = palm.detector_gate_errors(agg, palm.DEFAULT_THRESHOLDS)
        self.assertTrue(any("frame-level recall" in e for e in errors))

    def test_missing_threshold_makes_the_recall_check_fail_closed(self):
        agg = palm.aggregate_detector_parity([self.frame_with_prob(6.0, 6.0) for _ in range(25)])
        self.assertTrue(any("could not be computed" in e for e in palm.detector_gate_errors(agg, palm.DEFAULT_THRESHOLDS)))


class PairedNegativeComparisonTests(unittest.TestCase):
    @staticmethod
    def negative(fp_max_logit, int8_max_logit):
        fp = np.full((palm.EXPECTED_ANCHORS, 1), -10.0, dtype=np.float32)
        q = fp.copy()
        fp[3], q[3] = fp_max_logit, int8_max_logit
        return palm.negative_frame_metrics(fp, q, 0.95)

    def test_sign_test_p_values(self):
        self.assertEqual(palm.exact_one_sided_sign_test_p(0, 0), 1.0)
        self.assertAlmostEqual(palm.exact_one_sided_sign_test_p(9, 15), 0.30362, places=4)
        self.assertAlmostEqual(palm.exact_one_sided_sign_test_p(10, 10), 1 / 1024)
        with self.assertRaises(ValueError):
            palm.exact_one_sided_sign_test_p(5, 3)

    def test_paired_counts_and_rate_difference(self):
        frames = (
            [self.negative(6.0, 6.0)] * 4        # both false-positive
            + [self.negative(6.0, 0.0)] * 2      # FP32 only
            + [self.negative(0.0, 6.0)] * 3      # INT8 only
            + [self.negative(0.0, 0.0)] * 11     # neither
        )
        report = palm.aggregate_negative_metrics(frames, 0.95)
        paired = report["paired_comparison"]
        self.assertEqual(
            (paired["both_false_positive_frames"], paired["fp32_only_false_positive_frames"],
             paired["int8_only_false_positive_frames"], paired["neither_false_positive_frames"]),
            (4, 2, 3, 11),
        )
        self.assertAlmostEqual(paired["fpr_increase_percentage_points"], 100.0 * (7 - 6) / 20)
        self.assertAlmostEqual(paired["one_sided_p_int8_more_false_positives"], palm.exact_one_sided_sign_test_p(3, 5))
        self.assertEqual(report["gate_policy"], "reported_only_no_acceptance_threshold_configured")

    def test_fpr_gate_is_off_unless_a_limit_is_configured(self):
        frames = [self.negative(0.0, 6.0)] * 5 + [self.negative(0.0, 0.0)] * 15
        report = palm.aggregate_negative_metrics(frames, 0.95)   # +25 percentage points
        self.assertEqual(palm.negative_fpr_gate_errors(report, None), [])
        self.assertEqual(palm.negative_fpr_gate_errors(report, 30.0), [])
        self.assertEqual(len(palm.negative_fpr_gate_errors(report, 5.0)), 1)
        with self.assertRaises(ValueError):
            palm.negative_fpr_gate_errors(report, float("nan"))
        with self.assertRaises(ValueError):
            palm.negative_fpr_gate_errors(report, -1.0)


class LogitErrorClipTests(unittest.TestCase):
    def test_saturated_anchors_do_not_look_like_a_huge_error_when_clipped(self):
        anchors = [{"anchor": i, "fp32_logit": 100.0, "int8_logit": 15.9} for i in range(4)]
        raw = palm.logit_error_stats(anchors)
        clipped = palm.logit_error_stats(anchors, 16.0)
        self.assertLess(raw["error_mean"], -80.0)
        self.assertAlmostEqual(clipped["error_mean"], -0.1)
        self.assertEqual(clipped["clipped_to"], 16.0)
        self.assertIsNone(raw["clipped_to"])


if __name__ == "__main__":
    unittest.main()
