from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

from quantize_rtmpose_hand_litert_ptq import (
    build_calibration_data,
    evaluate_candidate_gates,
    cross_split_openimages_source_ids,
)


class LiteRTCalibrationPayloadTests(unittest.TestCase):
    def setUp(self):
        self.crops = [
            np.zeros((1, 3, 256, 256), dtype=np.float32),
            np.ones((1, 3, 256, 256), dtype=np.float32),
        ]
        self.input_details = [{"name": "serving_default_args_0", "shape": [1, 3, 256, 256]}]

    def test_flatbuffer_without_signatures_uses_serving_default_and_tensor_name(self):
        payload, info = build_calibration_data({}, self.input_details, self.crops)

        self.assertEqual(info["signature_key"], "serving_default")
        self.assertEqual(info["input_name"], "serving_default_args_0")
        self.assertEqual(len(payload["serving_default"]), 2)
        self.assertEqual(
            payload["serving_default"][0]["serving_default_args_0"].shape,
            (1, 3, 256, 256),
        )

    def test_signature_runner_input_name_is_used(self):
        payload, info = build_calibration_data(
            {"serving_default": {"inputs": ["args_0"], "outputs": ["out_x", "out_y"]}},
            self.input_details,
            self.crops,
        )

        self.assertEqual(info["input_name"], "args_0")
        self.assertIn("args_0", payload["serving_default"][0])

    def test_single_non_default_signature_is_supported(self):
        payload, info = build_calibration_data(
            {"pose": {"inputs": ["image"], "outputs": ["x", "y"]}},
            self.input_details,
            self.crops[:1],
        )

        self.assertEqual(info["signature_key"], "pose")
        self.assertIn("image", payload["pose"][0])

    def test_multiple_non_default_signatures_are_rejected_as_ambiguous(self):
        with self.assertRaisesRegex(ValueError, "multiple signatures"):
            build_calibration_data(
                {
                    "left": {"inputs": ["image"], "outputs": ["x", "y"]},
                    "right": {"inputs": ["image"], "outputs": ["x", "y"]},
                },
                self.input_details,
                self.crops[:1],
            )

    def test_bad_shape_and_empty_payload_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "must have shape"):
            build_calibration_data(
                {}, self.input_details, [np.zeros((1, 3, 224, 224), dtype=np.float32)]
            )
        with self.assertRaisesRegex(ValueError, "dataset is empty"):
            build_calibration_data({}, self.input_details, [])

    def test_non_finite_samples_are_rejected(self):
        bad = np.zeros((1, 3, 256, 256), dtype=np.float32)
        bad[0, 0, 0, 0] = np.nan
        with self.assertRaisesRegex(ValueError, "NaN or infinity"):
            build_calibration_data({}, self.input_details, [bad])


class QuantizationGatePolicyTests(unittest.TestCase):
    def test_synthetic_smoke_reports_parity_failure_without_failing_pipeline(self):
        parity_errors = ["decoded-joint drift exceeds smoke threshold"]
        result = evaluate_candidate_gates(
            structural_errors=[],
            parity_errors=parity_errors,
            smoke_test=True,
        )

        self.assertEqual(result["errors"], [])
        self.assertEqual(result["parity_gate_passed"], False)
        self.assertEqual(result["parity_gate_enforced"], False)
        self.assertEqual(parity_errors, ["decoded-joint drift exceeds smoke threshold"])

    def test_real_candidate_enforces_parity_failure(self):
        parity_errors = ["decoded-joint drift exceeds production threshold"]
        result = evaluate_candidate_gates(
            structural_errors=[],
            parity_errors=parity_errors,
            smoke_test=False,
        )

        self.assertEqual(result["errors"], parity_errors)
        self.assertEqual(result["parity_gate_passed"], False)
        self.assertEqual(result["parity_gate_enforced"], True)

    def test_smoke_never_suppresses_structural_or_integer_graph_failure(self):
        structural = ["operator graph contains float compute"]
        result = evaluate_candidate_gates(
            structural_errors=structural,
            parity_errors=["synthetic parity not meaningful"],
            smoke_test=True,
        )

        self.assertEqual(result["errors"], structural)
        self.assertFalse(result["parity_gate_passed"])
        self.assertFalse(result["parity_gate_enforced"])


class OpenImagesSplitLeakageTests(unittest.TestCase):
    def test_same_source_id_is_reported_as_leakage(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            calibration = root / "calibration"
            validation = root / "validation"
            calibration.mkdir()
            validation.mkdir()
            calibration_manifest = {
                "schema_version": 1, "status": "PASS", "split": "train",
                "samples": [{"source_image_id": "img-001"}],
            }
            validation_manifest = {
                "schema_version": 1, "status": "PASS", "split": "validation",
                "samples": [{"source_image_id": "img-001"}],
            }
            (calibration / "openimages_hand_rois_manifest.json").write_text(json.dumps(calibration_manifest))
            (validation / "openimages_hand_rois_manifest.json").write_text(json.dumps(validation_manifest))
            self.assertEqual(
                cross_split_openimages_source_ids(calibration, validation), ["img-001"]
            )

    def test_disjoint_source_ids_are_accepted(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            calibration = root / "calibration"
            validation = root / "validation"
            calibration.mkdir()
            validation.mkdir()
            (calibration / "openimages_hand_rois_manifest.json").write_text(json.dumps({
                "schema_version": 1, "status": "PASS", "split": "train",
                "samples": [{"source_image_id": "train-001"}],
            }))
            (validation / "openimages_hand_rois_manifest.json").write_text(json.dumps({
                "schema_version": 1, "status": "PASS", "split": "validation",
                "samples": [{"source_image_id": "validation-001"}],
            }))
            self.assertEqual(
                cross_split_openimages_source_ids(calibration, validation), []
            )

    def test_failed_or_malformed_manifest_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            calibration = root / "calibration"
            validation = root / "validation"
            calibration.mkdir()
            validation.mkdir()
            (calibration / "openimages_hand_rois_manifest.json").write_text(json.dumps({
                "schema_version": 1, "status": "FAILED", "split": "train", "samples": [],
            }))
            (validation / "openimages_hand_rois_manifest.json").write_text(json.dumps({
                "schema_version": 1, "status": "PASS", "split": "validation", "samples": [],
            }))
            with self.assertRaisesRegex(ValueError, "not a passing"):
                cross_split_openimages_source_ids(calibration, validation)


    def test_only_one_source_manifest_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            calibration = root / "calibration"
            validation = root / "validation"
            calibration.mkdir()
            validation.mkdir()
            (calibration / "openimages_hand_rois_manifest.json").write_text(json.dumps({
                "schema_version": 1, "status": "PASS", "split": "train",
                "samples": [{"source_image_id": "train-001"}],
            }))
            with self.assertRaisesRegex(ValueError, "both calibration and validation"):
                cross_split_openimages_source_ids(calibration, validation)


if __name__ == "__main__":
    unittest.main()
