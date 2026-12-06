import unittest

import numpy as np

import export_rtmpose_hand_int8 as export_module

from quantize_rtmpose_hand_litert_ptq import (
    ALLOWED_RECIPES,
    DEFAULT_RECIPE,
    DIAGNOSTIC_RECIPES,
    resolve_status,
)


class QuantizerRecipeStatusTests(unittest.TestCase):
    def test_default_recipe_is_unchanged_and_runtime_pending_when_clean(self):
        self.assertEqual(DEFAULT_RECIPE, "static_wi8_ai8")
        self.assertEqual(
            resolve_status(DEFAULT_RECIPE, [], False),
            "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE",
        )

    def test_diagnostic_recipes_can_never_reach_the_runtime_pending_status(self):
        self.assertTrue(DIAGNOSTIC_RECIPES)
        for name in DIAGNOSTIC_RECIPES:
            self.assertIn(name, ALLOWED_RECIPES)
            self.assertEqual(
                resolve_status(name, [], False), "DIAGNOSTIC_PARITY_PASS_NOT_FOR_RUNTIME"
            )

    def test_excluding_ops_is_always_diagnostic(self):
        self.assertEqual(
            resolve_status(DEFAULT_RECIPE, [], False, ("SOFTMAX",)),
            "DIAGNOSTIC_PARITY_PASS_NOT_FOR_RUNTIME",
        )
        self.assertEqual(resolve_status(DEFAULT_RECIPE, ["gate"], False, ("SOFTMAX",)), "REJECTED")

    def test_any_error_rejects_every_recipe(self):
        for name in ALLOWED_RECIPES:
            self.assertEqual(resolve_status(name, ["gate"], False), "REJECTED")

    def test_smoke_never_becomes_runtime_pending(self):
        for name in ALLOWED_RECIPES:
            self.assertEqual(resolve_status(name, [], True), "SMOKE_ONLY_NOT_FOR_RUNTIME")


class DiagnosticInt16GuardTests(unittest.TestCase):
    DETAIL = {
        "dtype": np.int16,
        "quantization_parameters": {"scales": [0.5], "zero_points": [0]},
    }

    def tearDown(self):
        export_module.DIAGNOSTIC_ALLOW_INT16 = False

    def test_int16_is_rejected_by_default(self):
        self.assertFalse(export_module.DIAGNOSTIC_ALLOW_INT16)
        with self.assertRaises(RuntimeError):
            export_module.dequantize_output(np.array([[2, -4]], dtype=np.int16), self.DETAIL)
        record = export_module.tensor_record({**self.DETAIL, "name": "t", "shape": [1, 2]})
        self.assertFalse(record["has_valid_affine_quantization"])

    def test_integer_input_dtype_is_not_silently_cast_without_affine_quantization(self):
        for dtype in (np.int16, np.int32):
            with self.subTest(dtype=dtype.__name__):
                detail = {**self.DETAIL, "dtype": dtype}
                with self.assertRaisesRegex(RuntimeError, "integer dtype"):
                    export_module.quantize_input(np.array([1.25, -2.5], dtype=np.float32), detail)

    def test_int16_is_dequantized_only_when_the_diagnostic_flag_is_set(self):
        export_module.DIAGNOSTIC_ALLOW_INT16 = True
        out = export_module.dequantize_output(np.array([[2, -4]], dtype=np.int16), self.DETAIL)
        self.assertEqual(out.tolist(), [[1.0, -2.0]])
        quantized = export_module.quantize_input(np.array([1.0, -2.0], dtype=np.float32), {**self.DETAIL, "dtype": np.int16})
        self.assertEqual(quantized.dtype, np.int16)
        self.assertEqual(quantized.tolist(), [2, -4])


if __name__ == "__main__":
    unittest.main()
