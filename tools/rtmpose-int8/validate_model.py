#!/usr/bin/env python3
"""Inspect an RTMPose-Hand TFLite/LiteRT artifact before Android integration.

This is a validator, not a quantizer. It refuses to call a model INT8 unless its
runtime-visible input and both SimCC outputs are integer tensors with valid
affine quantization metadata. It also reports float tensors that may prevent a
strict integer-only delegate path.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


EXPECTED_INPUT_SHAPE = [1, 3, 256, 256]
EXPECTED_OUTPUT_SHAPES = [[1, 21, 512], [1, 21, 512]]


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


def tensor_record(detail: dict) -> dict:
    qp = detail.get("quantization_parameters") or {}
    scales = [float(x) for x in qp.get("scales", [])]
    zero_points = [int(x) for x in qp.get("zero_points", [])]
    return {
        "name": str(detail.get("name", "")),
        "index": int(detail.get("index", -1)),
        "shape": [int(x) for x in detail.get("shape", [])],
        "dtype": getattr(detail.get("dtype"), "__name__", str(detail.get("dtype"))),
        "scales": scales,
        "zero_points": zero_points,
        "quantized_dimension": int(qp.get("quantized_dimension", 0)),
        "has_valid_affine_quantization": (
            len(scales) > 0
            and len(scales) == len(zero_points)
            and all(s > 0.0 for s in scales)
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
    inputs = [tensor_record(x) for x in interpreter.get_input_details()]
    outputs = [tensor_record(x) for x in interpreter.get_output_details()]
    all_tensors = [tensor_record(x) for x in interpreter.get_tensor_details()]

    errors: list[str] = []
    warnings: list[str] = []
    if len(inputs) != 1:
        errors.append(f"expected exactly 1 input tensor, found {len(inputs)}")
    elif inputs[0]["shape"] != EXPECTED_INPUT_SHAPE:
        errors.append(f"input shape must be {EXPECTED_INPUT_SHAPE}, got {inputs[0]['shape']}")
    if len(outputs) != 2:
        errors.append(f"expected exactly 2 SimCC outputs, found {len(outputs)}")
    elif [x["shape"] for x in outputs] != EXPECTED_OUTPUT_SHAPES:
        errors.append(f"outputs must be {EXPECTED_OUTPUT_SHAPES}, got {[x['shape'] for x in outputs]}")

    integer_types = {"int8", "uint8"}
    for label, tensors in (("input", inputs), ("output", outputs)):
        for tensor in tensors:
            if tensor["dtype"] not in integer_types:
                errors.append(f"{label} {tensor['name']} is {tensor['dtype']}, not int8/uint8")
            if not tensor["has_valid_affine_quantization"]:
                errors.append(f"{label} {tensor['name']} has missing/invalid quantization parameters")

    float_tensors = [x["name"] for x in all_tensors if x["dtype"] in {"float32", "float16"}]
    if float_tensors:
        warnings.append(
            f"{len(float_tensors)} float activation/constant tensors are exposed; "
            "inspect graph/operator placement before calling this full-integer INT8."
        )

    report = {
        "model": str(args.model.resolve()),
        "size_bytes": args.model.stat().st_size,
        "status": "INT8_IO_CONTRACT_PASS" if not errors else "REJECTED",
        "errors": errors,
        "warnings": warnings,
        "inputs": inputs,
        "outputs": outputs,
        "float_tensor_count": len(float_tensors),
        "float_tensor_names_sample": float_tensors[:30],
        "acceptance_note": (
            "Passing this check validates only the RTMPose tensor contract. "
            "It does not prove numerical accuracy, full integer graph execution, "
            "QNN DSP/HTP compatibility, or operator placement."
        ),
    }
    rendered = json.dumps(report, indent=2)
    print(rendered)
    if args.json_out:
        args.json_out.write_text(rendered + "\n", encoding="utf-8")
    return 0 if not errors else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(3)
