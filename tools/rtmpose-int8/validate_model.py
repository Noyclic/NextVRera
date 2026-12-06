#!/usr/bin/env python3
"""Inspect an RTMPose-Hand TFLite/LiteRT artifact before Android integration.

This is a validator, not a quantizer. It validates the public NCHW/SimCC I/O
contract and affine quantization metadata. It does not inspect operator
implementation, graph partitioning, numerical accuracy, or device placement.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path
from typing import Any

EXPECTED_INPUT_SHAPE = [1, 3, 256, 256]
EXPECTED_OUTPUT_SHAPES = [[1, 21, 512], [1, 21, 512]]
INTEGER_RANGES = {"int8": (-128, 127), "uint8": (0, 255)}


def load_interpreter(model: Path):
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        try:
            from tensorflow.lite import Interpreter
        except ImportError as exc:
            raise RuntimeError(
                "Install ai-edge-litert or tensorflow to inspect TFLite tensors."
            ) from exc
    return Interpreter(model_path=str(model))


def _dtype_name(dtype: Any) -> str:
    return str(getattr(dtype, "__name__", getattr(dtype, "name", dtype))).lower()


def tensor_record(detail: dict, *, allow_int16: bool = False) -> dict:
    qp = detail.get("quantization_parameters") or {}
    scales = [float(x) for x in qp.get("scales", [])]
    zero_points = [int(x) for x in qp.get("zero_points", [])]
    shape = [int(x) for x in detail.get("shape", [])]
    dtype = _dtype_name(detail.get("dtype"))
    quantized_dimension = int(qp.get("quantized_dimension", 0))
    integer_ranges = {**INTEGER_RANGES}
    if allow_int16:
        integer_ranges["int16"] = (-32768, 32767)

    valid = (
        dtype in integer_ranges
        and bool(scales)
        and len(scales) == len(zero_points)
        and all(math.isfinite(scale) and scale > 0.0 for scale in scales)
        and all(integer_ranges[dtype][0] <= zp <= integer_ranges[dtype][1]
                for zp in zero_points)
    )
    if valid and len(scales) > 1:
        valid = (
            0 <= quantized_dimension < len(shape)
            and shape[quantized_dimension] == len(scales)
        )

    return {
        "name": str(detail.get("name", "")),
        "index": int(detail.get("index", -1)),
        "shape": shape,
        "dtype": dtype,
        "scales": scales,
        "zero_points": zero_points,
        "quantized_dimension": quantized_dimension,
        "has_valid_affine_quantization": valid,
    }




FLOAT_COMPUTE_DTYPES = {"float16", "float32", "bfloat16"}
ALLOWED_INTEGER_GRAPH_DTYPES = {"int8", "uint8", "int32", "int64", "bool"}
QUANTIZATION_BOUNDARY_OPS = {"QUANTIZE", "DEQUANTIZE"}


def audit_operator_graph(
    interpreter: Any,
    *,
    allow_float_compute: bool = False,
    allow_int16: bool = False,
) -> dict:
    """Inspect operator-connected tensors; diagnostic allowances never imply runtime readiness."""
    get_ops = getattr(interpreter, "_get_ops_details", None)
    if not callable(get_ops):
        return {
            "status": "UNVERIFIED", "operator_count": 0,
            "float_compute_operator_count": None, "operators": [],
            "errors": ["LiteRT interpreter does not expose operator details; full-integer graph is unverified."],
        }

    tensors = {
        int(item.get("index", -1)): tensor_record(item, allow_int16=allow_int16)
        for item in interpreter.get_tensor_details()
    }
    float_compute_ops = []
    unsupported_dtype_ops = []
    operators = []
    errors = []
    try:
        raw_ops = get_ops()
        for ordinal, op in enumerate(raw_ops):
            name = str(op.get("op_name", "UNKNOWN")).upper()
            indices = [int(i) for i in list(op.get("inputs", [])) + list(op.get("outputs", [])) if int(i) >= 0]
            unknown = [i for i in indices if i not in tensors]
            if unknown:
                errors.append(f"operator {ordinal} ({name}) references unknown tensor indices: {unknown}")
            float_indices = sorted({i for i in indices if i in tensors and tensors[i]["dtype"] in FLOAT_COMPUTE_DTYPES})
            unsupported_indices = sorted({
                i for i in indices if i in tensors
                and tensors[i]["dtype"] not in (
                    ALLOWED_INTEGER_GRAPH_DTYPES
                    | ({"int16"} if allow_int16 else set())
                    | FLOAT_COMPUTE_DTYPES
                )
            })
            record = {
                "index": ordinal, "name": name,
                "float_tensor_indices": float_indices,
                "unsupported_dtype_tensor_indices": unsupported_indices,
            }
            operators.append(record)
            if name not in QUANTIZATION_BOUNDARY_OPS:
                if float_indices:
                    float_compute_ops.append(record)
                if unsupported_indices:
                    unsupported_dtype_ops.append(record)
    except Exception as exc:
        return {
            "status": "UNVERIFIED", "operator_count": 0,
            "float_compute_operator_count": None, "operators": [],
            "errors": [f"Could not inspect LiteRT operator graph: {type(exc).__name__}: {exc}"],
        }

    if not operators:
        errors.append("LiteRT interpreter returned an empty operator graph; full-integer graph cannot be verified.")
    if unsupported_dtype_ops:
        sample = ", ".join(f"{item['index']}:{item['name']}" for item in unsupported_dtype_ops[:20])
        errors.append(
            f"Found {len(unsupported_dtype_ops)} operator(s) connected to unsupported tensor dtypes; "
            f"graph is not proven integer-only. Examples: {sample}"
        )
    if float_compute_ops and not allow_float_compute:
        sample = ", ".join(f"{item['index']}:{item['name']}" for item in float_compute_ops[:20])
        errors.append(
            f"Found {len(float_compute_ops)} operator(s) connected to float tensors; "
            f"graph is not proven fully integer. Examples: {sample}"
        )
    if errors:
        status = "REJECTED"
    elif allow_float_compute or allow_int16:
        status = "DIAGNOSTIC_GRAPH_PASS"
    else:
        status = "FULL_INTEGER_GRAPH_PASS"
    return {
        "status": status,
        "operator_count": len(operators),
        "float_compute_operator_count": len(float_compute_ops),
        "unsupported_dtype_operator_count": len(unsupported_dtype_ops),
        "float_compute_operators": float_compute_ops[:50],
        "unsupported_dtype_operators": unsupported_dtype_ops[:50],
        "operators": operators,
        "errors": errors,
        "diagnostic_allowances": {
            "float_compute": bool(allow_float_compute),
            "int16": bool(allow_int16),
        },
        "acceptance_note": (
            "Quantize/Dequantize boundary operators are listed but excluded. "
            + (
                "FLOAT compute is permitted only for an explicitly diagnostic run and is listed, not certified integer-only. "
                if allow_float_compute else
                "Any non-boundary operator connected to FLOAT compute tensors rejects the full-integer claim. "
            )
            + (
                "INT16 is permitted only for an explicitly diagnostic run and is not a production/runtime compatibility claim."
                if allow_int16 else
                "INT16 compute tensors are rejected."
            )
        ),
    }


def validate_contract(inputs: list[dict], outputs: list[dict],
                      all_tensors: list[dict]) -> dict:
    errors: list[str] = []
    warnings: list[str] = []

    if len(inputs) != 1:
        errors.append(f"expected exactly 1 input tensor, found {len(inputs)}")
    elif inputs[0]["shape"] != EXPECTED_INPUT_SHAPE:
        errors.append(
            f"input shape must be {EXPECTED_INPUT_SHAPE}, got {inputs[0]['shape']}"
        )

    if len(outputs) != 2:
        errors.append(f"expected exactly 2 SimCC outputs, found {len(outputs)}")
    elif [item["shape"] for item in outputs] != EXPECTED_OUTPUT_SHAPES:
        errors.append(
            f"outputs must be {EXPECTED_OUTPUT_SHAPES}, got "
            f"{[item['shape'] for item in outputs]}"
        )

    for label, tensors in (("input", inputs), ("output", outputs)):
        for tensor in tensors:
            if tensor["dtype"] not in INTEGER_RANGES:
                errors.append(
                    f"{label} {tensor['name']} is {tensor['dtype']}, not int8/uint8"
                )
            if not tensor["has_valid_affine_quantization"]:
                errors.append(
                    f"{label} {tensor['name']} has missing/invalid affine "
                    "quantization metadata (scale/zero-point/range/axis)"
                )

    # get_tensor_details() includes constants as well as graph intermediates.
    # This inventory is deliberately not described as an activation/operator audit.
    float_tensors = [
        item["name"] for item in all_tensors
        if item["dtype"] in {"float32", "float16", "bfloat16"}
    ]
    if float_tensors:
        warnings.append(
            f"{len(float_tensors)} float tensors appear in the tensor inventory; "
            "this includes constants and intermediates and is not an operator "
            "coverage verdict. Inspect the graph separately."
        )

    return {
        "status": "INT8_IO_CONTRACT_PASS" if not errors else "REJECTED",
        "errors": errors,
        "warnings": warnings,
        "inputs": inputs,
        "outputs": outputs,
        "float_tensor_inventory_count": len(float_tensors),
        "float_tensor_inventory_sample": float_tensors[:30],
        "acceptance_note": (
            "Passing validates only public RTMPose tensor shapes and I/O "
            "quantization metadata. It does not prove numerical accuracy, a "
            "fully integer graph, QNN DSP/HTP compatibility, or operator placement."
        ),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("model", type=Path)
    parser.add_argument("--json-out", type=Path)
    args = parser.parse_args()

    if not args.model.is_file():
        parser.error(f"model file does not exist: {args.model}")

    interpreter = load_interpreter(args.model)
    interpreter.allocate_tensors()
    inputs = [tensor_record(item) for item in interpreter.get_input_details()]
    outputs = [tensor_record(item) for item in interpreter.get_output_details()]
    all_tensors = [tensor_record(item) for item in interpreter.get_tensor_details()]

    report = validate_contract(inputs, outputs, all_tensors)
    report.update({
        "model": str(args.model.resolve()),
        "size_bytes": args.model.stat().st_size,
    })
    rendered = json.dumps(report, indent=2)
    print(rendered)
    if args.json_out:
        args.json_out.write_text(rendered + "\n", encoding="utf-8")
    return 0 if not report["errors"] else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(3)
