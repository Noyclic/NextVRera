#!/usr/bin/env python3
"""Static INT8 PTQ for an FP32 RTMPose-M Hand LiteRT baseline.

This is a post-training quantization path. It never trains or modifies the
official checkpoint. Smoke-only synthetic crops can validate the pipeline,
but can never create a runtime-eligible artifact.
"""
from __future__ import annotations

import argparse
import importlib.metadata
import json
import math
import sys
from pathlib import Path

from export_rtmpose_hand_int8 import (
    EXPECTED_INPUT,
    EXPECTED_OUTPUTS,
    aggregate_parity_rows,
    audit_image_directory,
    collect_div_operator_diagnostics,
    compare_predictions,
    cross_split_duplicate_hashes,
    interpreter_class,
    load_crop,
    manifest_entries,
    parity_gate_errors,
    parity_thresholds_valid,
    run_litert,
    select_image_entries,
    sha256_file,
    tensor_record,
)
from validate_model import audit_operator_graph




def cross_split_openimages_source_ids(
    calibration_dir: Path,
    validation_dir: Path,
) -> list[str]:
    """Fail closed on reused Open Images source IDs across calibration/validation."""
    manifest_name = "openimages_hand_rois_manifest.json"

    def read_ids(root: Path, expected_split: str) -> set[str] | None:
        path = root / manifest_name
        if not path.exists():
            return None
        try:
            document = json.loads(path.read_text(encoding="utf-8"))
        except Exception as exc:
            raise ValueError(f"Cannot read Open Images ROI manifest {path}: {exc}") from exc
        if document.get("status") != "PASS" or document.get("schema_version") != 1:
            raise ValueError(f"Open Images ROI manifest is not a passing schema-1 manifest: {path}")
        if document.get("split") != expected_split:
            raise ValueError(
                f"Open Images ROI manifest {path} must declare split {expected_split!r}."
            )
        samples = document.get("samples")
        if not isinstance(samples, list):
            raise ValueError(f"Open Images ROI manifest has no samples list: {path}")
        ids: set[str] = set()
        for sample in samples:
            if not isinstance(sample, dict):
                raise ValueError(f"Malformed sample record in {path}")
            image_id = sample.get("source_image_id")
            if not isinstance(image_id, str) or not image_id.strip():
                raise ValueError(f"Missing source_image_id in {path}")
            ids.add(image_id.strip())
        return ids

    calibration_ids = read_ids(calibration_dir, "train")
    validation_ids = read_ids(validation_dir, "validation")
    if calibration_ids is None and validation_ids is None:
        return []
    if calibration_ids is None or validation_ids is None:
        raise ValueError(
            "Open Images source-split leakage cannot be checked: both calibration "
            "and validation ROI manifests must be present, or neither may be present."
        )
    return sorted(calibration_ids.intersection(validation_ids))

def build_calibration_data(
    signature_list: dict,
    input_details: list[dict],
    crops: list,
) -> tuple[dict, dict]:
    """Build LiteRT Quantizer's signature-keyed float32 calibration payload."""
    import numpy as np

    if len(input_details) != 1:
        raise ValueError(
            f"Expected exactly one FP32 input tensor, found {len(input_details)}."
        )
    signature_key = "serving_default"
    if signature_list:
        if signature_key not in signature_list:
            if len(signature_list) == 1:
                signature_key = next(iter(signature_list))
            else:
                raise ValueError(
                    "FP32 LiteRT model has multiple signatures but no unique "
                    "'serving_default' signature."
                )
        signature_inputs = list(signature_list[signature_key].get("inputs", []))
        if len(signature_inputs) != 1:
            raise ValueError(
                f"Expected one signature input, found {signature_inputs}."
            )
        input_name = str(signature_inputs[0])
    else:
        input_name = str(input_details[0]["name"])

    samples = []
    for index, crop in enumerate(crops):
        value = np.asarray(crop, dtype=np.float32)
        if list(value.shape) != EXPECTED_INPUT:
            raise ValueError(
                f"Calibration crop {index} must have shape {EXPECTED_INPUT}, "
                f"got {list(value.shape)}."
            )
        if not np.all(np.isfinite(value)):
            raise ValueError(f"Calibration crop {index} contains NaN or infinity.")
        samples.append({input_name: value})
    if not samples:
        raise ValueError("Calibration dataset is empty.")
    payload = {signature_key: samples}
    return payload, {
        "signature_key": signature_key,
        "input_name": input_name,
        "sample_count": len(samples),
        "input_shape": EXPECTED_INPUT,
    }




def evaluate_candidate_gates(
    structural_errors: list[str],
    parity_errors: list[str],
    smoke_test: bool,
) -> dict:
    """Keep structural failures fatal; report but do not enforce parity on synthetic smoke data."""
    structural = list(structural_errors)
    parity = list(parity_errors)
    return {
        "errors": structural + ([] if smoke_test else parity),
        "parity_gate_passed": not parity,
        "parity_gate_enforced": not smoke_test,
    }

def write_report(path: Path, report: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


DEFAULT_RECIPE = "static_wi8_ai8"
# Diagnostic-only recipes help locate where INT8 parity is lost. They are never
# eligible for the runtime: 16-bit activations are not a deployment target here.
DIAGNOSTIC_RECIPES = ("static_wi8_ai16",)
ALLOWED_RECIPES = (DEFAULT_RECIPE, *DIAGNOSTIC_RECIPES)


def resolve_status(recipe_name: str, errors: list, smoke_test: bool, exclude_ops=()) -> str:
    """Final report status; diagnostic runs can never reach the runtime-pending status."""
    if errors:
        return "REJECTED"
    if smoke_test:
        return "SMOKE_ONLY_NOT_FOR_RUNTIME"
    if recipe_name != DEFAULT_RECIPE or exclude_ops:
        return "DIAGNOSTIC_PARITY_PASS_NOT_FOR_RUNTIME"
    return "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fp32-model", type=Path, required=True)
    parser.add_argument("--fp32-report", type=Path, required=True,
                        help="Must be a passing report from the official-checkpoint FP32 exporter.")
    parser.add_argument("--calibration-dir", type=Path, required=True)
    parser.add_argument("--validation-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--calibration-limit", type=int, default=512)
    parser.add_argument("--validation-limit", type=int, default=128)
    parser.add_argument("--seed", type=int, default=20261202)
    parser.add_argument("--num-threads", type=int, default=4)
    parser.add_argument("--max-mean-error-px", type=float, default=2.0)
    parser.add_argument("--max-p95-error-px", type=float, default=4.0)
    parser.add_argument("--max-joint-error-px", type=float, default=12.0)
    parser.add_argument("--min-within-4px-percent", type=float, default=95.0)
    parser.add_argument("--max-image-mean-error-px", type=float, default=4.0)
    parser.add_argument("--max-image-p95-error-px", type=float, default=8.0)
    parser.add_argument(
        "--exclude-ops",
        default="",
        help="Comma-separated TFLite operation names left unquantized (for example "
             "SOFTMAX,BATCH_MATMUL). Diagnostic only: the result is never runtime-eligible.",
    )
    parser.add_argument(
        "--recipe",
        choices=ALLOWED_RECIPES,
        default=DEFAULT_RECIPE,
        help="Quantization recipe. Anything other than the default is diagnostic only "
             "and can never produce a runtime-eligible model.",
    )
    parser.add_argument("--smoke-test", action="store_true",
                        help="Use synthetic smoke-only crops; never mark the model runtime eligible.")
    args = parser.parse_args()
    report_path = args.report or args.output.with_suffix(".report.json")
    thresholds = {
        "max_mean_error_px": args.max_mean_error_px,
        "max_p95_error_px": args.max_p95_error_px,
        "min_within_4px_percent": args.min_within_4px_percent,
        "max_image_mean_error_px": args.max_image_mean_error_px,
        "max_image_p95_error_px": args.max_image_p95_error_px,
        "max_joint_error_px": args.max_joint_error_px,
    }
    if not args.fp32_model.is_file() or not args.fp32_report.is_file():
        parser.error("FP32 model and its passing report must both exist.")
    if not args.calibration_dir.is_dir() or not args.validation_dir.is_dir():
        parser.error("Both calibration and validation directories must exist.")
    if args.calibration_limit < 1 or args.validation_limit < 1 or args.num_threads < 1:
        parser.error("Image limits and thread count must be positive.")
    if not parity_thresholds_valid(
        thresholds["max_mean_error_px"], thresholds["max_p95_error_px"],
        thresholds["min_within_4px_percent"], thresholds["max_image_mean_error_px"],
        thresholds["max_image_p95_error_px"], thresholds["max_joint_error_px"],
    ):
        parser.error("Parity thresholds must be finite/positive and percentage must be in [0,100].")

    try:
        baseline_report = json.loads(args.fp32_report.read_text(encoding="utf-8"))
    except Exception as exc:
        parser.error(f"Cannot read FP32 report: {type(exc).__name__}: {exc}")
    if baseline_report.get("status") != "FP32_BASELINE_PASS":
        parser.error(
            f"FP32 baseline report is not passing: {baseline_report.get('status')!r}"
        )
    fp32_hash = sha256_file(args.fp32_model)
    if baseline_report.get("model_sha256") != fp32_hash:
        parser.error("FP32 baseline model SHA-256 does not match its passing report.")

    calibration_inventory = audit_image_directory(args.calibration_dir)
    validation_inventory = audit_image_directory(args.validation_dir)
    overlap = cross_split_duplicate_hashes(calibration_inventory, validation_inventory)
    if overlap:
        parser.error(
            f"Calibration/validation leakage: {len(overlap)} identical image(s) "
            "found across the complete directories."
        )
    try:
        source_overlap = cross_split_openimages_source_ids(
            args.calibration_dir, args.validation_dir
        )
    except ValueError as exc:
        parser.error(str(exc))
    if source_overlap:
        parser.error(
            "Calibration/validation source-image leakage: "
            f"{len(source_overlap)} Open Images source image ID(s) overlap "
            f"(examples: {source_overlap[:5]})."
        )
    calibration_entries = select_image_entries(
        calibration_inventory, args.calibration_limit, args.seed
    )
    validation_entries = select_image_entries(
        validation_inventory, args.validation_limit, args.seed + 1
    )
    calibration_paths = [item["path"] for item in calibration_entries]
    validation_paths = [item["path"] for item in validation_entries]
    exclude_ops = tuple(x.strip() for x in args.exclude_ops.split(",") if x.strip())
    import export_rtmpose_hand_int8 as _export_module
    # 16-bit tensors are accepted only while measuring a diagnostic recipe.
    _export_module.DIAGNOSTIC_ALLOW_INT16 = args.recipe in DIAGNOSTIC_RECIPES
    report = {
        "status": "FAILED",
        "runtime_eligible": False,
        "smoke_test": bool(args.smoke_test),
        "quantizer": "Google LiteRT Quantizer",
        "quantizer_version": None,
        "recipe": args.recipe,
        "diagnostic_recipe": args.recipe != DEFAULT_RECIPE or bool(exclude_ops),
        "excluded_ops": list(exclude_ops),
        "calibration_mode": "CALIBRATION_PROFILER_BASED",
        "fp32_model": str(args.fp32_model.resolve()),
        "fp32_model_sha256": fp32_hash,
        "fp32_report_sha256": sha256_file(args.fp32_report),
        "output": str(args.output.resolve()),
        "parity_thresholds": thresholds,
        "errors": [],
        "limitations": [
            "This is post-training static quantization; it does not train or modify the official checkpoint.",
            "Parity is measured against the FP32 LiteRT graph, not ground-truth hand annotations.",
            "Open Images V7 contributes hand bounding boxes only; its crops cannot establish 21-landmark accuracy.",
            "QNN HTP and QNN DSP must be probed separately on the physical Redmi target.",
            "A passing export on GitHub Actions does not prove deployment or speed on the phone.",
            *(
                ["The calibration/validation crops are synthetic smoke data; this artifact is NEVER runtime eligible."]
                if args.smoke_test else []
            ),
        ],
    }
    try:
        import numpy as np
        from litert_quantizer import calibrator, quantizer, recipe

        report["quantizer_version"] = importlib.metadata.version("litert-quantizer")
        if report["quantizer_version"] != "0.11.0":
            raise RuntimeError(
                f"Expected pinned LiteRT Quantizer 0.11.0, found {report['quantizer_version']}."
            )

        fp32_interpreter = interpreter_class()(model_path=str(args.fp32_model))
        fp32_interpreter.allocate_tensors()
        fp32_inputs = fp32_interpreter.get_input_details()
        fp32_outputs = fp32_interpreter.get_output_details()
        if (
            len(fp32_inputs) != 1
            or list(fp32_inputs[0]["shape"]) != EXPECTED_INPUT
            or np.dtype(fp32_inputs[0]["dtype"]).name != "float32"
        ):
            raise RuntimeError("FP32 model input contract is not [1,3,256,256] float32.")
        if (
            len(fp32_outputs) != 2
            or [list(item["shape"]) for item in fp32_outputs] != EXPECTED_OUTPUTS
            or any(np.dtype(item["dtype"]).name != "float32" for item in fp32_outputs)
        ):
            raise RuntimeError("FP32 model must expose two ordered float32 SimCC [1,21,512] outputs.")

        calibration_crops = [load_crop(path) for path in calibration_paths]
        calibration_data, calibration_mapping = build_calibration_data(
            fp32_interpreter.get_signature_list()
            if callable(getattr(fp32_interpreter, "get_signature_list", None))
            else {},
            fp32_inputs,
            calibration_crops,
        )
        report["calibration_mapping"] = calibration_mapping
        report["dataset_sampling"] = {
            "seed": args.seed,
            "strategy": "deterministic random sample without replacement; selected paths sorted before inference",
            "calibration_available_count": len(calibration_inventory),
            "validation_available_count": len(validation_inventory),
            "calibration": manifest_entries(calibration_entries, args.calibration_dir),
            "validation": manifest_entries(validation_entries, args.validation_dir),
        }

        quantizer_instance = quantizer.Quantizer(str(args.fp32_model))
        quantizer_instance.load_quantization_recipe(getattr(recipe, args.recipe)())
        unknown_ops = [name for name in exclude_ops if name not in recipe.TFLOperationName.__members__]
        if unknown_ops:
            raise ValueError(f"Unknown --exclude-ops names: {unknown_ops}")
        for op_name in exclude_ops:
            # Diagnostic only: leave this operation type in float to find sensitive layers.
            quantizer_instance.update_quantization_recipe(
                regex=".*",
                operation_name=recipe.TFLOperationName[op_name],
                algorithm_key=recipe.AlgorithmName.NO_QUANTIZE,
            )
        if not quantizer_instance.need_calibration:
            raise RuntimeError(f"{args.recipe} unexpectedly reports that calibration is not required.")
        calibration_result = quantizer_instance.calibrate(
            calibration_data,
            num_threads=args.num_threads,
            mode=calibrator.CalibrationMode.CALIBRATION_PROFILER_BASED,
        )
        if not calibration_result:
            raise RuntimeError("LiteRT Quantizer returned an empty calibration result.")
        report["calibration_tensor_count"] = len(calibration_result)
        quantized_result = quantizer_instance.quantize(
            calibration_result=calibration_result
        )
        args.output.parent.mkdir(parents=True, exist_ok=True)
        quantized_result.export_model(str(args.output))
        if not args.output.is_file() or args.output.stat().st_size <= 0:
            raise RuntimeError("LiteRT Quantizer did not create an output model.")

        interpreter = interpreter_class()(model_path=str(args.output))
        interpreter.allocate_tensors()
        input_records = [
            tensor_record(item) for item in interpreter.get_input_details()
        ]
        output_records = [
            tensor_record(item) for item in interpreter.get_output_details()
        ]
        report["inputs"] = input_records
        report["outputs"] = output_records
        errors = []
        if len(input_records) != 1 or input_records[0]["shape"] != EXPECTED_INPUT:
            errors.append(f"INT8 input shape contract mismatch: {input_records}")
        if len(output_records) != 2 or [x["shape"] for x in output_records] != EXPECTED_OUTPUTS:
            errors.append(f"INT8 SimCC output shape contract mismatch: {output_records}")
        for label, records in (("input", input_records), ("output", output_records)):
            for record in records:
                if args.recipe == DEFAULT_RECIPE and record["dtype"] not in ("int8", "uint8"):
                    errors.append(f"{label} {record['name']} is {record['dtype']}, not int8/uint8.")
                if not record["has_valid_affine_quantization"]:
                    errors.append(f"{label} {record['name']} has invalid affine quantization.")
        diagnostic_mode = args.recipe != DEFAULT_RECIPE or bool(exclude_ops)
        graph_audit = audit_operator_graph(
            interpreter,
            allow_float_compute=diagnostic_mode,
            allow_int16=args.recipe in DIAGNOSTIC_RECIPES,
        )
        report["operator_graph_audit"] = graph_audit
        errors.extend(graph_audit["errors"])

        parity_rows = []
        for image_path in validation_paths:
            image = load_crop(image_path)
            baseline_prediction = run_litert(fp32_interpreter, image)
            try:
                candidate_prediction = run_litert(interpreter, image)
            except Exception as exc:
                report["div_operator_diagnostics"] = collect_div_operator_diagnostics(
                    interpreter, include_runtime_values=True
                )
                raise RuntimeError(
                    f"Quantized LiteRT invoke failed on {image_path.name}: {type(exc).__name__}: {exc}"
                ) from exc
            parity_rows.append(
                compare_predictions(baseline_prediction, candidate_prediction)
            )
        report["parity_vs_fp32"] = aggregate_parity_rows(parity_rows)
        parity_errors = parity_gate_errors(
            report["parity_vs_fp32"],
            "INT8 LiteRT candidate vs FP32 LiteRT baseline",
            max_mean_error_px=thresholds["max_mean_error_px"],
            max_p95_error_px=thresholds["max_p95_error_px"],
            min_within_4px_percent=thresholds["min_within_4px_percent"],
            max_image_mean_error_px=thresholds["max_image_mean_error_px"],
            max_image_p95_error_px=thresholds["max_image_p95_error_px"],
            max_joint_error_px=thresholds["max_joint_error_px"],
        )
        gate_result = evaluate_candidate_gates(
            structural_errors=errors,
            parity_errors=parity_errors,
            smoke_test=bool(args.smoke_test),
        )
        errors = gate_result["errors"]
        report["parity_gate_errors"] = parity_errors
        report["parity_gate_passed"] = gate_result["parity_gate_passed"]
        report["parity_gate_enforced"] = gate_result["parity_gate_enforced"]
        report["errors"] = errors
        report["status"] = resolve_status(args.recipe, errors, bool(args.smoke_test), exclude_ops)
        report["model_size_bytes"] = args.output.stat().st_size
        report["model_sha256"] = sha256_file(args.output)
        report["runtime_eligible"] = False
        report["next_gates"] = [
            "Use licensed, diverse Open Images hand crops for calibration and a source-disjoint held-out split for FP32-vs-INT8 parity.",
            "For keypoint-accuracy claims, separately obtain a permitted 21-landmark benchmark and evaluate predictions against its ground-truth points.",
            "Open Images box-only validation must not be reported as a 21-landmark accuracy result.",
            "Confirm exact integer operator coverage and numerical parity on those real crops.",
            "Probe QNN HTP and QNN DSP separately on the physical Redmi Note 13; reject silent CPU fallback.",
            "Only after provider placement is proven, add a separate LiteRT INT8 runner and leave MediaPipe/FP16 paths intact.",
        ]
    except Exception as exc:
        report["errors"].append(f"{type(exc).__name__}: {exc}")
        if args.output.is_file():
            report["model_size_bytes"] = args.output.stat().st_size
            report["model_sha256"] = sha256_file(args.output)
    write_report(report_path, report)
    print(json.dumps(report, indent=2))
    return 0 if report["status"] in (
        "SMOKE_ONLY_NOT_FOR_RUNTIME",
        "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE",
        "DIAGNOSTIC_PARITY_PASS_NOT_FOR_RUNTIME",
    ) else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"ERROR: {error}", file=sys.stderr)
        raise SystemExit(3)
