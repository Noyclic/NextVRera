from __future__ import annotations

import unittest

import numpy as np

from quantize_rtmpose_hand_litert_ptq import build_calibration_data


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


if __name__ == "__main__":
    unittest.main()
