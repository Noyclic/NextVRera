import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import validate_model as validator


def tensor(name, shape, dtype="int8", scales=(0.02,), zero_points=(0,),
           quantized_dimension=0, index=0):
    return validator.tensor_record({
        "name": name,
        "index": index,
        "shape": shape,
        "dtype": dtype,
        "quantization_parameters": {
            "scales": scales,
            "zero_points": zero_points,
            "quantized_dimension": quantized_dimension,
        },
    })

class TensorRecordTests(unittest.TestCase):
    def make_detail(self, dtype="int8", scales=(0.02,), zero_points=(0,),
                    shape=(1, 3, 256, 256), axis=0):
        return {
            "name": "input",
            "index": 0,
            "shape": shape,
            "dtype": dtype,
            "quantization_parameters": {
                "scales": scales,
                "zero_points": zero_points,
                "quantized_dimension": axis,
            },
        }

    def test_accepts_valid_int8_and_uint8_affine_metadata(self):
        for dtype, zero_point in (("int8", 0), ("uint8", 128)):
            record = validator.tensor_record(
                self.make_detail(dtype=dtype, zero_points=(zero_point,))
            )
            self.assertTrue(record["has_valid_affine_quantization"])

    def test_rejects_non_finite_or_non_positive_scales(self):
        for scale in (0.0, -0.1, float("nan"), float("inf")):
            record = validator.tensor_record(
                self.make_detail(scales=(scale,))
            )
            self.assertFalse(record["has_valid_affine_quantization"])

    def test_rejects_zero_point_outside_dtype_range(self):
        record = validator.tensor_record(
            self.make_detail(dtype="int8", zero_points=(128,))
        )
        self.assertFalse(record["has_valid_affine_quantization"])

    def test_rejects_per_axis_metadata_with_wrong_axis_length(self):
        record = validator.tensor_record(
            self.make_detail(shape=(1, 3, 4), scales=(0.1, 0.2),
                             zero_points=(0, 0), axis=1)
        )
        self.assertFalse(record["has_valid_affine_quantization"])

    def test_accepts_valid_per_axis_metadata(self):
        record = validator.tensor_record(
            self.make_detail(shape=(1, 3, 4), scales=(0.1, 0.2, 0.3),
                             zero_points=(0, 0, 0), axis=1)
        )
        self.assertTrue(record["has_valid_affine_quantization"])


class FakeInterpreter:
    def __init__(self, tensors, ops, expose=True):
        self._tensors = tensors
        self._ops = ops
        if not expose:
            self._get_ops_details = None

    def get_tensor_details(self):
        return self._tensors

    def _get_ops_details(self):
        return self._ops


class GraphAuditTests(unittest.TestCase):
    def make_tensor(self, index, dtype):
        return {
            "name": f"tensor_{index}", "index": index, "shape": [1],
            "dtype": dtype,
            "quantization_parameters": {
                "scales": [0.1] if dtype in ("int8", "uint8") else [],
                "zero_points": [0] if dtype in ("int8", "uint8") else [],
                "quantized_dimension": 0,
            },
        }

    def test_accepts_integer_compute_with_quantize_dequantize_boundaries(self):
        interpreter = FakeInterpreter(
            [self.make_tensor(0, "int8"), self.make_tensor(1, "float32"),
             self.make_tensor(2, "int8")],
            [{"op_name": "DEQUANTIZE", "inputs": [0], "outputs": [1]},
             {"op_name": "CONV_2D", "inputs": [0, 0], "outputs": [2]},
             {"op_name": "QUANTIZE", "inputs": [1], "outputs": [2]}],
        )
        report = validator.audit_operator_graph(interpreter)
        self.assertEqual(report["status"], "FULL_INTEGER_GRAPH_PASS")
        self.assertEqual(report["float_compute_operator_count"], 0)

    def test_rejects_float_compute_operator(self):
        interpreter = FakeInterpreter(
            [self.make_tensor(0, "float32"), self.make_tensor(1, "float32")],
            [{"op_name": "CONV_2D", "inputs": [0], "outputs": [1]}],
        )
        report = validator.audit_operator_graph(interpreter)
        self.assertEqual(report["status"], "REJECTED")
        self.assertEqual(report["float_compute_operator_count"], 1)

    def test_diagnostic_audit_can_report_float_compute_without_claiming_integer_graph(self):
        interpreter = FakeInterpreter(
            [self.make_tensor(0, "float32"), self.make_tensor(1, "float32")],
            [{"op_name": "SOFTMAX", "inputs": [0], "outputs": [1]}],
        )
        report = validator.audit_operator_graph(interpreter, allow_float_compute=True)
        self.assertEqual(report["status"], "DIAGNOSTIC_GRAPH_PASS")
        self.assertEqual(report["float_compute_operator_count"], 1)
        self.assertEqual(report["errors"], [])
        self.assertTrue(report["diagnostic_allowances"]["float_compute"])
        self.assertIn("not certified integer-only", report["acceptance_note"])

    def test_int16_graph_is_allowed_only_by_diagnostic_audit_flag(self):
        interpreter = FakeInterpreter(
            [
                {"name": "a", "index": 0, "shape": [1], "dtype": "int16",
                 "quantization_parameters": {"scales": [0.25], "zero_points": [0], "quantized_dimension": 0}},
                {"name": "b", "index": 1, "shape": [1], "dtype": "int16",
                 "quantization_parameters": {"scales": [0.25], "zero_points": [0], "quantized_dimension": 0}},
            ],
            [{"op_name": "ADD", "inputs": [0, 0], "outputs": [1]}],
        )
        strict = validator.audit_operator_graph(interpreter)
        diagnostic = validator.audit_operator_graph(interpreter, allow_int16=True)
        self.assertEqual(strict["status"], "REJECTED")
        self.assertEqual(diagnostic["status"], "DIAGNOSTIC_GRAPH_PASS")
        self.assertEqual(diagnostic["unsupported_dtype_operator_count"], 0)
        self.assertTrue(diagnostic["diagnostic_allowances"]["int16"])

    def test_diagnostic_float_allowance_does_not_allow_unknown_or_unsupported_dtypes(self):
        interpreter = FakeInterpreter(
            [self.make_tensor(0, "int16"), self.make_tensor(1, "int16")],
            [{"op_name": "ADD", "inputs": [0, 0], "outputs": [1]}],
        )
        report = validator.audit_operator_graph(interpreter, allow_float_compute=True)
        self.assertEqual(report["status"], "REJECTED")
        self.assertGreater(report["unsupported_dtype_operator_count"], 0)

    def test_rejects_non_integer_compute_tensor_dtype(self):
        interpreter = FakeInterpreter(
            [self.make_tensor(0, "int16"), self.make_tensor(1, "int16")],
            [{"op_name": "ADD", "inputs": [0, 0], "outputs": [1]}],
        )
        report = validator.audit_operator_graph(interpreter)
        self.assertEqual(report["status"], "REJECTED")
        self.assertEqual(report["unsupported_dtype_operator_count"], 1)

    def test_fails_closed_when_operator_details_unavailable(self):
        interpreter = FakeInterpreter([], [], expose=False)
        report = validator.audit_operator_graph(interpreter)
        self.assertEqual(report["status"], "UNVERIFIED")
        self.assertTrue(report["errors"])

    def test_rejects_empty_operator_graph(self):
        report = validator.audit_operator_graph(FakeInterpreter([], []))
        self.assertEqual(report["status"], "REJECTED")
        self.assertTrue(any("empty operator graph" in error for error in report["errors"]))


class ContractTests(unittest.TestCase):
    def setUp(self):
        self.inputs = [tensor("image", (1, 3, 256, 256), index=0)]
        self.outputs = [
            tensor("simcc_x", (1, 21, 512), index=1),
            tensor("simcc_y", (1, 21, 512), index=2),
        ]

    def test_accepts_expected_two_simcc_outputs(self):
        report = validator.validate_contract(self.inputs, self.outputs, [])
        self.assertEqual(report["status"], "INT8_IO_CONTRACT_PASS")
        self.assertEqual(report["errors"], [])

    def test_rejects_fp16_input(self):
        inputs = [tensor("image", (1, 3, 256, 256), dtype="float16")]
        report = validator.validate_contract(inputs, self.outputs, [])
        self.assertEqual(report["status"], "REJECTED")
        self.assertTrue(any("not int8/uint8" in error for error in report["errors"]))

    def test_rejects_wrong_output_shape(self):
        outputs = [
            tensor("simcc_x", (1, 21, 511), index=1),
            tensor("simcc_y", (1, 21, 512), index=2),
        ]
        report = validator.validate_contract(self.inputs, outputs, [])
        self.assertEqual(report["status"], "REJECTED")
        self.assertTrue(any("outputs must be" in error for error in report["errors"]))

    def test_float_inventory_is_warning_not_false_operator_verdict(self):
        report = validator.validate_contract(
            self.inputs, self.outputs, [tensor("weight_constant", (4,), dtype="float32")]
        )
        self.assertEqual(report["status"], "INT8_IO_CONTRACT_PASS")
        self.assertEqual(report["float_tensor_inventory_count"], 1)
        self.assertIn("not an operator coverage verdict", report["warnings"][0])

    def test_rejects_wrong_input_count_and_output_count(self):
        report = validator.validate_contract([], self.outputs[:1], [])
        self.assertEqual(report["status"], "REJECTED")
        self.assertTrue(any("exactly 1 input" in error for error in report["errors"]))
        self.assertTrue(any("exactly 2 SimCC outputs" in error for error in report["errors"]))




class OptionalDependencyStubTests(unittest.TestCase):
    def test_official_source_hash_gate_rejects_modified_checkpoint(self):
        import hashlib
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        import export_rtmpose_hand_int8 as exporter

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            config = root / "configs/hand_2d_keypoint/rtmpose/hand5/model.py"
            base = root / "configs/_base_/default_runtime.py"
            checkpoint = root / "weights/model.pth"
            for path in (config, base, checkpoint):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes((path.name + "-trusted").encode())
            hashes = {
                "OFFICIAL_CONFIG_SHA256": hashlib.sha256(config.read_bytes()).hexdigest(),
                "OFFICIAL_BASE_RUNTIME_SHA256": hashlib.sha256(base.read_bytes()).hexdigest(),
                "OFFICIAL_CHECKPOINT_SHA256": hashlib.sha256(checkpoint.read_bytes()).hexdigest(),
            }
            with patch.multiple(exporter, **hashes):
                verified = exporter.verify_official_source_artifacts(config, checkpoint)
                self.assertEqual(verified["checkpoint"], hashes["OFFICIAL_CHECKPOINT_SHA256"])
                checkpoint.write_bytes(b"modified checkpoint")
                with self.assertRaisesRegex(ValueError, "checkpoint SHA-256 mismatch"):
                    exporter.verify_official_source_artifacts(config, checkpoint)

    def test_official_source_hash_gate_rejects_remote_or_missing_checkpoint(self):
        import hashlib
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        import export_rtmpose_hand_int8 as exporter

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            config = root / "configs/hand_2d_keypoint/rtmpose/hand5/model.py"
            base = root / "configs/_base_/default_runtime.py"
            config.parent.mkdir(parents=True, exist_ok=True)
            base.parent.mkdir(parents=True, exist_ok=True)
            config.write_bytes(b"official config fixture")
            base.write_bytes(b"official base fixture")
            hashes = {
                "OFFICIAL_CONFIG_SHA256": hashlib.sha256(config.read_bytes()).hexdigest(),
                "OFFICIAL_BASE_RUNTIME_SHA256": hashlib.sha256(base.read_bytes()).hexdigest(),
            }
            with patch.multiple(exporter, **hashes):
                with self.assertRaisesRegex(ValueError, "Official checkpoint file is missing"):
                    exporter.verify_official_source_artifacts(
                        config, Path("https://example.invalid/model.pth")
                    )

    def test_stub_setup_failure_restores_inspect_and_removes_partial_stubs(self):
        import inspect
        import sys
        from unittest.mock import patch
        import export_rtmpose_hand_int8 as exporter

        original_getsourcefile = inspect.getsourcefile
        original_import_module = exporter.importlib.import_module

        def fail_during_mmdet_setup(name, *args, **kwargs):
            if name == "mmdet":
                raise ModuleNotFoundError("simulated missing mmdet", name="mmdet")
            if name == "mmdet.models":
                raise RuntimeError("simulated failure after creating the mmdet stub")
            return original_import_module(name, *args, **kwargs)

        prior_mmdet = sys.modules.pop("mmdet", None)
        try:
            with patch.object(exporter.importlib, "import_module", side_effect=fail_during_mmdet_setup):
                with self.assertRaisesRegex(RuntimeError, "simulated failure"):
                    exporter.install_mmpose_import_stubs()
            self.assertIs(inspect.getsourcefile, original_getsourcefile)
            self.assertNotIn("mmdet", sys.modules)
        finally:
            sys.modules.pop("mmdet", None)
            if prior_mmdet is not None:
                sys.modules["mmdet"] = prior_mmdet

    def test_existing_real_module_is_never_replaced(self):
        import inspect
        import sys
        import types
        from pathlib import Path

        sys.path.insert(0, str(Path(__file__).resolve().parent))
        from export_rtmpose_hand_int8 import install_mmpose_import_stubs

        fake = types.ModuleType("mmdet")
        original = sys.modules.get("mmdet")
        sys.modules["mmdet"] = fake
        original_getsourcefile = inspect.getsourcefile
        injected = {}
        try:
            hook, injected = install_mmpose_import_stubs()
            self.assertIs(sys.modules["mmdet"], fake)
            self.assertNotIn("mmdet", injected)
        finally:
            inspect.getsourcefile = original_getsourcefile
            for module_name, stub_module in injected.items():
                if sys.modules.get(module_name) is stub_module:
                    del sys.modules[module_name]
            sys.modules.pop("mmdet", None)
            if original is not None:
                sys.modules["mmdet"] = original


if __name__ == "__main__":
    unittest.main()
