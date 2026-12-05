from __future__ import annotations

import unittest

import numpy as np

from export_rtmpose_hand_int8 import (
    collect_div_operator_diagnostics,
    mark_export_graph_eval,
    module_training_summary,
)


class _FakeModule:
    def __init__(self, training: bool = True):
        self.training = training
        self.child = _FakeChild(training=True)

    def modules(self):
        return iter((self, self.child))

    def eval(self):
        raise AssertionError("ExportedProgram GraphModule.eval() must not be called")


class _FakeChild:
    def __init__(self, training: bool):
        self.training = training


class _FakeInterpreter:
    def __init__(self):
        self._details = [
            {
                "index": 10, "name": "div_numerator", "shape": [2],
                "dtype": np.int8,
                "quantization_parameters": {"scales": np.asarray([0.25]),
                                            "zero_points": np.asarray([-1]),
                                            "quantized_dimension": 0},
            },
            {
                "index": 11, "name": "div_denominator", "shape": [2],
                "dtype": np.int8,
                "quantization_parameters": {"scales": np.asarray([0.5]),
                                            "zero_points": np.asarray([7]),
                                            "quantized_dimension": 0},
            },
            {
                "index": 12, "name": "div_output", "shape": [2],
                "dtype": np.int8,
                "quantization_parameters": {"scales": np.asarray([0.125]),
                                            "zero_points": np.asarray([0]),
                                            "quantized_dimension": 0},
            },
        ]

    def _get_ops_details(self):
        return [{"index": 363, "op_name": "DIV", "inputs": [10, 11], "outputs": [12]}]

    def get_tensor_details(self):
        return self._details

    def get_tensor(self, index: int):
        values = {
            10: np.asarray([3, 5], dtype=np.int8),
            11: np.asarray([7, 7], dtype=np.int8),
            12: np.asarray([0, 0], dtype=np.int8),
        }
        return values[index]


class ExportModeAndDivDiagnosticTests(unittest.TestCase):
    def test_export_graph_mode_is_marked_eval_without_calling_eval(self):
        module = _FakeModule(training=True)

        summary = mark_export_graph_eval(module, "fake exported graph")

        self.assertFalse(module.training)
        self.assertFalse(module.child.training)
        self.assertEqual(summary["training_module_count"], 0)
        self.assertEqual(module_training_summary(module)["module_count"], 2)

    def test_div_diagnostic_maps_denominator_and_quantized_zero(self):
        report = collect_div_operator_diagnostics(
            _FakeInterpreter(), include_runtime_values=True
        )

        self.assertEqual(report["status"], "AVAILABLE")
        self.assertEqual(report["div_count"], 1)
        operator = report["operators"][0]
        self.assertEqual(operator["node_index"], 363)
        self.assertEqual(operator["operator"], "DIV")
        denominator = operator["inputs"][1]
        self.assertEqual(denominator["role"], "denominator")
        self.assertEqual(denominator["name"], "div_denominator")
        self.assertTrue(denominator["runtime_values"]["all_quantized_zero"])
        self.assertEqual(
            denominator["runtime_values"]["quantized_zero_fraction"], 1.0
        )

    def test_missing_operator_introspection_fails_explicitly(self):
        report = collect_div_operator_diagnostics(object())
        self.assertEqual(report["status"], "UNAVAILABLE")
        self.assertEqual(report["div_count"], 0)
        self.assertIn("does not expose operator details", report["error"])


if __name__ == "__main__":
    unittest.main()
