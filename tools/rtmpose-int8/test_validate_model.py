import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import validate_model as validator


def tensor(name, shape, dtype="int8", scales=(0.02,), zero_points=(0,),
           quantized_dimension=0, index=0):
    return {
        "name": name,
        "index": index,
        "shape": list(shape),
        "dtype": dtype,
        "scales": list(scales),
        "zero_points": list(zero_points),
        "quantized_dimension": quantized_dimension,
        "has_valid_affine_quantization": validator.tensor_record({
            "name": name,
            "index": index,
            "shape": shape,
            "dtype": type(dtype, (), {}) if False else dtype,
            "quantization_parameters": {
                "scales": scales,
                "zero_points": zero_points,
                "quantized_dimension": quantized_dimension,
            },
        })["has_valid_affine_quantization"],
    }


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


if __name__ == "__main__":
    unittest.main()
