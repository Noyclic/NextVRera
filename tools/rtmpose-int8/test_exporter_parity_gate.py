import math
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from export_rtmpose_hand_int8 import parity_gate_errors, parity_thresholds_valid

GOOD = {
    "joint_count": 21,
    "image_count": 1,
    "max_image_mean_error_px": 0.8,
    "max_image_p95_error_px": 2.5,
    "max_error_px": 3.1,
    "mean_error_px": 0.8,
    "p95_error_px": 2.5,
    "joints_within_4px_percent": 98.0,
}


class RtmposeParityGateTests(unittest.TestCase):
    def gate(self, metrics):
        return parity_gate_errors(
            metrics, "PyTorch reference", max_mean_error_px=2.0,
            max_p95_error_px=4.0, min_within_4px_percent=95.0,
            max_image_mean_error_px=4.0, max_image_p95_error_px=8.0,
            max_joint_error_px=12.0,
        )

    def test_accepts_reference_parity_inside_thresholds(self):
        self.assertEqual(self.gate(GOOD), [])

    def test_thresholds_reject_nan_and_infinity(self):
        self.assertFalse(parity_thresholds_valid(math.nan, 4.0, 95.0, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, math.inf, 95.0, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, math.nan, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, 95.0, math.inf, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, 95.0, 4.0, 8.0, math.inf))

    def test_thresholds_reject_invalid_ranges_and_accept_boundaries(self):
        self.assertFalse(parity_thresholds_valid(0.0, 4.0, 95.0, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, -1.0, 95.0, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, 100.1, 4.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, 95.0, 0.0, 8.0, 12.0))
        self.assertFalse(parity_thresholds_valid(2.0, 4.0, 95.0, 4.0, 8.0, 0.0))
        self.assertTrue(parity_thresholds_valid(2.0, 4.0, 0.0, 4.0, 8.0, 12.0))
        self.assertTrue(parity_thresholds_valid(2.0, 4.0, 100.0, 4.0, 8.0, 12.0))

    def test_rejects_excessive_mean_error(self):
        errors = self.gate({**GOOD, "mean_error_px": 2.1})
        self.assertTrue(any("mean decoded-joint drift" in item for item in errors))

    def test_rejects_excessive_p95_error(self):
        errors = self.gate({**GOOD, "p95_error_px": 4.1})
        self.assertTrue(any("P95 decoded-joint drift" in item for item in errors))

    def test_rejects_low_fraction_within_four_pixels(self):
        errors = self.gate({**GOOD, "joints_within_4px_percent": 94.9})
        self.assertTrue(any("within 4px" in item for item in errors))

    def test_rejects_missing_or_too_small_validation_set(self):
        self.assertTrue(self.gate(None))
        self.assertTrue(self.gate({
            "joint_count": 20, "mean_error_px": 0.1,
            "p95_error_px": 0.2, "joints_within_4px_percent": 100.0,
        }))

    def test_rejects_non_finite_metrics(self):
        errors = self.gate({**GOOD, "p95_error_px": math.inf})
        self.assertTrue(any("NaN or infinity" in item for item in errors))

    def test_rejects_negative_error_metrics(self):
        for key in ("mean_error_px", "p95_error_px",
                    "max_image_mean_error_px", "max_image_p95_error_px", "max_error_px"):
            with self.subTest(key=key):
                self.assertTrue(self.gate({**GOOD, key: -0.01}))

    def test_rejects_out_of_range_joint_percentage(self):
        self.assertTrue(self.gate({**GOOD, "joints_within_4px_percent": -0.1}))
        self.assertTrue(self.gate({**GOOD, "joints_within_4px_percent": 100.1}))

    def test_rejects_invalid_counts_without_raising(self):
        self.assertTrue(self.gate({**GOOD, "joint_count": math.nan}))
        self.assertTrue(self.gate({**GOOD, "image_count": math.inf}))
        self.assertTrue(self.gate({**GOOD, "joint_count": 21.5}))

    def test_rejects_inconsistent_joint_and_image_counts(self):
        self.assertTrue(self.gate({**GOOD, "joint_count": 42, "image_count": 1}))
        self.assertTrue(self.gate({**GOOD, "joint_count": 20, "image_count": 1}))

    def test_rejects_single_crop_outlier_hidden_by_global_average(self):
        errors = self.gate({**GOOD, "max_image_mean_error_px": 4.1})
        self.assertTrue(any("worst per-image mean drift" in item for item in errors))

    def test_rejects_single_crop_p95_outlier(self):
        errors = self.gate({**GOOD, "max_image_p95_error_px": 8.1})
        self.assertTrue(any("worst per-image P95 drift" in item for item in errors))

    def test_rejects_one_catastrophic_joint_hidden_by_global_p95(self):
        errors = self.gate({**GOOD, "max_error_px": 12.1})
        self.assertTrue(any("worst single-joint drift" in item for item in errors))


class OfficialCheckpointSafeGlobalsTests(unittest.TestCase):
    def test_allowlists_observed_numpy_dtype_classes_only(self):
        import numpy as np
        from export_rtmpose_hand_int8 import official_numpy_checkpoint_safe_globals

        allowed = official_numpy_checkpoint_safe_globals(np)
        self.assertIn(np.core.multiarray._reconstruct, allowed)
        self.assertIn(np.core.multiarray.scalar, allowed)
        self.assertIn(np.ndarray, allowed)
        self.assertIn(np.dtype, allowed)

        numpy_dtypes = getattr(np, "dtypes", None)
        for name in ("UInt8DType", "Float32DType"):
            dtype_class = getattr(numpy_dtypes, name, None)
            if dtype_class is not None:
                self.assertIn(dtype_class, allowed)

        # The allowlist must not become a general-purpose pickle escape hatch.
        import os
        self.assertNotIn(os.system, allowed)


class LegacyChumpyCompatibilityTests(unittest.TestCase):
    def test_numpy_and_inspect_aliases_are_scoped_and_restored(self):
        import inspect
        import numpy as np
        from export_rtmpose_hand_int8 import legacy_chumpy_import_compatibility

        aliases = ("bool", "int", "float", "complex", "object", "unicode", "str")
        missing_before = {name for name in aliases if name not in vars(np)}
        getargspec_was_missing = not hasattr(inspect, "getargspec")

        with legacy_chumpy_import_compatibility():
            self.assertTrue(all(hasattr(np, name) for name in aliases))
            self.assertTrue(callable(inspect.getargspec))
            self.assertEqual(inspect.getargspec(lambda value: value).args, ["value"])

        self.assertTrue(all(name not in vars(np) for name in missing_before))
        if getargspec_was_missing:
            self.assertFalse(hasattr(inspect, "getargspec"))


class LiteRtOutputDequantizationTests(unittest.TestCase):
    def test_dequantizes_per_tensor_int8_and_uint8(self):
        import numpy as np
        from export_rtmpose_hand_int8 import dequantize_output

        int8 = dequantize_output(
            np.asarray([-3, 0, 5], dtype=np.int8),
            {"dtype": np.int8, "quantization_parameters": {
                "scales": [0.25], "zero_points": [-1],
            }},
        )
        np.testing.assert_allclose(int8, [-0.5, 0.25, 1.5])

        uint8 = dequantize_output(
            np.asarray([0, 128, 255], dtype=np.uint8),
            {"dtype": np.uint8, "quantization_parameters": {
                "scales": [0.5], "zero_points": [128],
            }},
        )
        np.testing.assert_allclose(uint8, [-64.0, 0.0, 63.5])

    def test_dequantizes_per_axis_simcc_outputs_on_declared_axis(self):
        import numpy as np
        from export_rtmpose_hand_int8 import dequantize_output

        quantized = np.asarray(
            [[[2, 4], [6, 8], [10, 12]]], dtype=np.int8
        )
        decoded = dequantize_output(
            quantized,
            {"dtype": np.int8, "quantization_parameters": {
                "scales": [0.5, 0.25, 0.125],
                "zero_points": [0, 2, -2],
                "quantized_dimension": 1,
            }},
        )
        np.testing.assert_allclose(
            decoded, [[[1.0, 2.0], [1.0, 1.5], [1.5, 1.75]]]
        )

    def test_rejects_per_axis_metadata_with_invalid_axis_or_dimension(self):
        import numpy as np
        from export_rtmpose_hand_int8 import dequantize_output

        value = np.zeros((1, 3, 2), dtype=np.int8)
        base = {"dtype": np.int8, "quantization_parameters": {
            "scales": [0.5, 0.25, 0.125], "zero_points": [0, 0, 0],
            "quantized_dimension": 1,
        }}
        for axis in (-1, 3, 2):
            with self.subTest(axis=axis):
                detail = {**base, "quantization_parameters": {
                    **base["quantization_parameters"], "quantized_dimension": axis,
                }}
                with self.assertRaisesRegex(RuntimeError, "per-axis quantization"):
                    dequantize_output(value, detail)

    def test_rejects_invalid_scale_zero_point_and_unexpected_integer_dtype(self):
        import numpy as np
        from export_rtmpose_hand_int8 import dequantize_output

        value = np.asarray([1, 2], dtype=np.int8)
        cases = [
            {"scales": [0.0], "zero_points": [0]},
            {"scales": [float("nan")], "zero_points": [0]},
            {"scales": [0.5, 0.25], "zero_points": [0]},
            {"scales": [0.5], "zero_points": [128]},
            {"scales": [0.5], "zero_points": [0.5]},
        ]
        for qp in cases:
            with self.subTest(qp=qp):
                with self.assertRaisesRegex(RuntimeError, "affine quantization|zero-points"):
                    dequantize_output(value, {"dtype": np.int8, "quantization_parameters": qp})
        with self.assertRaisesRegex(RuntimeError, "neither float nor supported"):
            dequantize_output(
                np.asarray([1, 2], dtype=np.int16),
                {"dtype": np.int16, "quantization_parameters": {}},
            )


if __name__ == "__main__":
    unittest.main()
