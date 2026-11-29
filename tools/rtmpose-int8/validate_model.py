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


def tensor_record(detail: dict) -> dict:
    qp = detail.get("quantization_parameters") or {}
    scales = [float(x) for x in qp.get("scales", [])]
    zero_points = [int(x) for x in qp.get("zero_points", [])]
    shape = [int(x) for x in detail.get("shape", [])]
    dtype = _dtype_name(detail.get("dtype"))
    quantized_dimension = int(qp.get("quantized_dimension", 0))

    valid = (
        dtype in INTEGER_RANGES
        and bool(scales)
        and len(scales) == len(zero_points)
        and all(math.isfinite(scale) and scale > 0.0 for scale in scales)
        and all(INTEGER_RANGES[dtype][0] <= zp <= INTEGER_RANGES[dtype][1]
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
