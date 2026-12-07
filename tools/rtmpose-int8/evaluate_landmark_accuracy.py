#!/usr/bin/env python3
"""Measure RTMPose-M Hand predictions against a separately labelled 21-point set.

Images must already be prepared as 256x256 square hand ROIs with the exact
crop transform used by the evaluated model. Ground-truth points use that crop's pixel coordinates. COCO visibility values
are 0=unlabelled, 1=labelled but occluded, and 2=visible. Datasets without
visibility labels may explicitly select unstratified scoring; the evaluator
never invents occlusion classes. This measures landmark accuracy, not model
parity or runtime eligibility.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import statistics
import sys
from urllib.parse import urlparse
from pathlib import Path
from typing import Any, Sequence

KEYPOINT_NAMES = (
    "wrist",
    "thumb1", "thumb2", "thumb3", "thumb4",
    "forefinger1", "forefinger2", "forefinger3", "forefinger4",
    "middle_finger1", "middle_finger2", "middle_finger3", "middle_finger4",
    "ring_finger1", "ring_finger2", "ring_finger3", "ring_finger4",
    "pinky_finger1", "pinky_finger2", "pinky_finger3", "pinky_finger4",
)
IMAGE_SIZE = 256
VERA_PCK_ALPHAS = (0.02, 0.05, 0.10)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_manifest(document: Any) -> list[dict]:
    if not isinstance(document, dict) or document.get("schema_version") != 1:
        raise ValueError("Ground-truth manifest must be a schema_version=1 object.")
    dataset = document.get("dataset")
    if not isinstance(dataset, dict):
        raise ValueError("Manifest must include dataset metadata.")
    for field in ("name", "license", "source_url", "attribution"):
        value = dataset.get(field)
        if not isinstance(value, str) or not value.strip():
            raise ValueError(f"Dataset metadata field {field!r} must be a non-empty string.")
    if document.get("split") not in {"validation", "test"}:
        raise ValueError("Ground-truth evaluation requires a validation or test split.")
    allow_duplicate_content = document.get("allow_duplicate_image_content", False)
    if not isinstance(allow_duplicate_content, bool):
        raise ValueError("allow_duplicate_image_content must be a boolean when present.")
    if allow_duplicate_content and not (
        document.get("split") == "test" and dataset.get("source_dataset") == "VERA-Hand"
    ):
        raise ValueError("Duplicate crop content is only permitted for the held-out VERA-Hand test split.")
    if document.get("coordinate_space") != "crop_256_pixels":
        raise ValueError("coordinate_space must be 'crop_256_pixels'.")
    if document.get("keypoint_names") != list(KEYPOINT_NAMES):
        raise ValueError("keypoint_names must exactly match the pinned MMPose Hand5 21-point order.")

    smoke_only = document.get("smoke_only", False)
    if not isinstance(smoke_only, bool):
        raise ValueError("smoke_only must be a boolean when present.")
    visibility_semantics = document.get("visibility_semantics", "coco_visibility")
    if visibility_semantics not in {"coco_visibility", "unstratified_annotated_points"}:
        raise ValueError("visibility_semantics must be coco_visibility or unstratified_annotated_points.")
    samples = document.get("samples")
    if not isinstance(samples, list) or not samples:
        raise ValueError("Manifest must contain at least one labelled sample.")
    seen_paths: set[str] = set()
    seen_hashes: set[str] = set()
    normalized = []
    for index, sample in enumerate(samples):
        if not isinstance(sample, dict):
            raise ValueError(f"Sample {index} must be an object.")
        relative = sample.get("image")
        if not isinstance(relative, str) or not relative.strip():
            raise ValueError(f"Sample {index} has no image path.")
        image_path = Path(relative)
        if image_path.is_absolute() or ".." in image_path.parts:
            raise ValueError(f"Sample {index} image path must stay inside the image directory.")
        normalized_path = image_path.as_posix()
        if normalized_path in seen_paths:
            raise ValueError(f"Duplicate image path in manifest: {normalized_path}")
        seen_paths.add(normalized_path)

        digest = sample.get("image_sha256")
        if not isinstance(digest, str) or len(digest) != 64 or any(
            character not in "0123456789abcdef" for character in digest.casefold()
        ):
            raise ValueError(f"Sample {index} needs a 64-character SHA-256.")
        digest = digest.casefold()
        if digest in seen_hashes and not allow_duplicate_content:
            raise ValueError(f"Duplicate image SHA-256 in manifest: {normalized_path}")
        seen_hashes.add(digest)

        points = sample.get("keypoints")
        if not isinstance(points, list) or len(points) != 21:
            raise ValueError(f"Sample {index} must contain exactly 21 ordered keypoints.")
        visible_count = 0
        clean_points = []
        for point_index, point in enumerate(points):
            if not isinstance(point, (list, tuple)) or len(point) != 3:
                raise ValueError(f"Sample {index} keypoint {point_index} must be [x,y,visibility].")
            x, y, visibility = point
            if isinstance(x, bool) or isinstance(y, bool):
                raise ValueError(f"Sample {index} keypoint {point_index} coordinates must be numeric.")
            try:
                x, y = float(x), float(y)
            except (TypeError, ValueError) as exc:
                raise ValueError(f"Sample {index} keypoint {point_index} coordinates must be numeric.") from exc
            if not math.isfinite(x) or not math.isfinite(y) or not (0.0 <= x < IMAGE_SIZE) or not (0.0 <= y < IMAGE_SIZE):
                raise ValueError(f"Sample {index} keypoint {point_index} must be finite and inside the 256x256 crop.")
            if isinstance(visibility, bool) or not isinstance(visibility, int) or visibility not in (0, 1, 2):
                raise ValueError(f"Sample {index} keypoint {point_index} visibility must be 0, 1, or 2.")
            visibility = int(visibility)
            if visibility_semantics == "unstratified_annotated_points" and visibility == 1:
                raise ValueError(
                    f"Sample {index} keypoint {point_index}: unstratified datasets must use visibility 0 or 2; "
                    "do not invent an occluded class."
                )
            visible_count += int(visibility > 0)
            clean_points.append([x, y, visibility])
        if visible_count == 0:
            raise ValueError(f"Sample {index} has no labelled keypoints.")
        hand_size_px = sample.get("hand_size_px")
        crop_side_px = sample.get("crop_side_px")
        if hand_size_px is not None:
            if isinstance(hand_size_px, bool):
                raise ValueError(f"Sample {index} hand_size_px cannot be boolean.")
            try:
                hand_size_px = float(hand_size_px)
            except (TypeError, ValueError) as exc:
                raise ValueError(f"Sample {index} hand_size_px must be numeric.") from exc
            if not math.isfinite(hand_size_px) or hand_size_px <= 0:
                raise ValueError(f"Sample {index} hand_size_px must be finite and positive.")
        if crop_side_px is not None:
            if isinstance(crop_side_px, bool) or not isinstance(crop_side_px, int) or crop_side_px <= 0:
                raise ValueError(f"Sample {index} crop_side_px must be a positive JSON integer.")
        if hand_size_px is not None and crop_side_px is None:
            raise ValueError(f"Sample {index} has hand_size_px but no crop_side_px.")
        if dataset.get("source_dataset") == "COCO-WholeBody":
            provenance_fields = (
                "source_image_id", "source_annotation_id", "source_image_url",
                "image_license_id", "image_license_name", "image_license_url",
                "hand_side",
            )
            for field in provenance_fields:
                value = sample.get(field)
                if not isinstance(value, (str, int)) or not str(value).strip():
                    raise ValueError(
                        f"COCO-WholeBody sample {index} requires per-image provenance field {field!r}."
                    )
            if sample["hand_side"] not in {"left", "right"}:
                raise ValueError(f"COCO-WholeBody sample {index} has invalid hand_side.")
            for field in ("source_image_url", "image_license_url"):
                url = urlparse(str(sample[field]))
                if url.scheme not in {"http", "https"} or not url.netloc:
                    raise ValueError(
                        f"COCO-WholeBody sample {index} has invalid {field}."
                    )
        normalized_sample = {
            "image": normalized_path,
            "image_sha256": digest,
            "keypoints": clean_points,
            "labelled_joint_count": visible_count,
        }
        for field in (
            "source_image_id", "source_annotation_id", "source_image_url",
            "image_license_id", "image_license_name", "image_license_url",
            "hand_side", "source_video_id", "source_frame", "source_frame_sha256",
            "source_hand_index", "bbox_source", "bbox_xyxy_pixels",
            "in_frame_keypoint_count", "labelled_keypoint_count", "dropped_keypoint_count",
            "hand_size_px", "hand_size_source", "crop_side_px",
        ):
            if field in sample:
                normalized_sample[field] = sample[field]
        normalized.append(normalized_sample)
    return normalized


def validate_sample_files(samples: list[dict], images_dir: Path) -> None:
    root = images_dir.resolve(strict=True)
    if not root.is_dir():
        raise ValueError(f"Images path is not a directory: {root}")
    from PIL import Image

    for sample in samples:
        path = (root / sample["image"]).resolve(strict=True)
        if not path.is_relative_to(root):
            raise ValueError(f"Image path escapes the image directory: {sample['image']}")
        if not path.is_file():
            raise ValueError(f"Image is not a regular file: {sample['image']}")
        actual_hash = sha256_file(path)
        if actual_hash != sample["image_sha256"]:
            raise ValueError(f"SHA-256 mismatch for labelled image: {sample['image']}")
        try:
            with Image.open(path) as image:
                image.verify()
            with Image.open(path) as image:
                if image.size != (IMAGE_SIZE, IMAGE_SIZE):
                    raise ValueError(
                        f"Labelled image {sample['image']} must be 256x256, got {image.size}."
                    )
        except Exception as exc:
            if isinstance(exc, ValueError) and str(exc).startswith("Labelled image"):
                raise
            raise ValueError(f"Cannot decode labelled image {sample['image']}: {exc}") from exc


def score_sample(predicted: Sequence[Sequence[float]], keypoints: Sequence[Sequence[float]]) -> dict:
    """Score one hand and retain visibility strata for honest occlusion analysis."""
    if len(predicted) != 21 or len(keypoints) != 21:
        raise ValueError("Predictions and ground truth must both contain exactly 21 points.")
    errors: list[float] = []
    joint_errors: dict[int, float] = {}
    visibility_errors: dict[int, list[float]] = {1: [], 2: []}
    for index, (prediction, truth) in enumerate(zip(predicted, keypoints)):
        if not isinstance(prediction, (list, tuple)) or len(prediction) != 2:
            raise ValueError(f"Prediction at keypoint {index} must be [x,y].")
        if not isinstance(truth, (list, tuple)) or len(truth) != 3:
            raise ValueError(f"Ground truth at keypoint {index} must be [x,y,visibility].")
        raw_visibility = truth[2]
        if isinstance(raw_visibility, bool) or not isinstance(raw_visibility, int) or raw_visibility not in (0, 1, 2):
            raise ValueError(f"Visibility at keypoint {index} must be integer 0, 1, or 2.")
        visibility = int(raw_visibility)
        if visibility == 0:
            continue
        if any(isinstance(value, bool) for value in (*prediction, *truth[:2])):
            raise ValueError(f"Boolean coordinate at keypoint {index}.")
        try:
            px, py = float(prediction[0]), float(prediction[1])
            gx, gy = float(truth[0]), float(truth[1])
        except (TypeError, ValueError) as exc:
            raise ValueError(f"Non-numeric coordinate at keypoint {index}.") from exc
        if not all(math.isfinite(value) for value in (px, py, gx, gy)):
            raise ValueError(f"Non-finite coordinate at keypoint {index}.")
        error = math.hypot(px - gx, py - gy)
        errors.append(error)
        joint_errors[index] = error
        visibility_errors[visibility].append(error)
    if not errors:
        raise ValueError("A sample has no labelled keypoints to score.")
    return {
        "labelled_joint_count": len(errors),
        "mean_error_px": statistics.fmean(errors),
        "median_error_px": statistics.median(errors),
        "max_error_px": max(errors),
        "pck_2px_percent": sum(error <= 2.0 for error in errors) / len(errors) * 100.0,
        "pck_4px_percent": sum(error <= 4.0 for error in errors) / len(errors) * 100.0,
        "pck_8px_percent": sum(error <= 8.0 for error in errors) / len(errors) * 100.0,
        "_joint_errors_px": errors,
        "_joint_errors_by_index": joint_errors,
        "_visibility_errors": visibility_errors,
    }


def summarize_vera_hand_scale_metrics(scored: dict, sample: dict) -> dict | None:
    """Compute VERA-scale PCK/MPJPE from crop errors without inventing scale.

    Crop-space errors are mapped back to source-frame pixels using the exact
    square crop side, then normalized by the VERA hand scale (distance from
    source wrist 0 to middle MCP 9, with official per-video/side fallbacks).
    Aggregation across a hand is over its annotated keypoints.
    """
    hand_size = sample.get("hand_size_px")
    crop_side = sample.get("crop_side_px")
    if hand_size is None or crop_side is None:
        return None
    hand_size = float(hand_size)
    crop_side = int(crop_side)
    if not math.isfinite(hand_size) or hand_size <= 0 or crop_side <= 0:
        raise ValueError("VERA hand size and crop side must be finite and positive.")
    original_scale = crop_side / float(IMAGE_SIZE)
    normalized_errors = [
        (float(error) * original_scale) / hand_size
        for error in scored["_joint_errors_by_index"].values()
    ]
    if not normalized_errors:
        return None
    return {
        "hand_size_px": hand_size,
        "hand_size_source": sample.get("hand_size_source", "provided"),
        "crop_side_px": crop_side,
        "labelled_joint_count": len(normalized_errors),
        "normalized_mpjpe": statistics.fmean(normalized_errors),
        "pck": {
            f"{alpha:.2f}": {
                "correct": sum(error <= alpha for error in normalized_errors),
                "eligible": len(normalized_errors),
                "percent": sum(error <= alpha for error in normalized_errors) / len(normalized_errors) * 100.0,
            }
            for alpha in VERA_PCK_ALPHAS
        },
        "interpretation": (
            "PCK thresholds are fractions of the canonical source-frame hand size; "
            "crop-space errors were scaled back to source-frame pixels first."
        ),
    }


def aggregate_vera_hand_scale_metrics(scored_samples: list[dict], samples: list[dict]) -> dict:
    if len(scored_samples) != len(samples):
        raise ValueError("Scored samples and source samples must have identical lengths.")
    normalized_errors: list[float] = []
    normalized_pck_hits = {alpha: 0 for alpha in VERA_PCK_ALPHAS}
    eligible_count = 0
    hands_with_scale = 0
    hands_without_scale = 0
    for scored, sample in zip(scored_samples, samples):
        detail = summarize_vera_hand_scale_metrics(scored, sample)
        if detail is None:
            hands_without_scale += 1
            continue
        hands_with_scale += 1
        hand_size = detail["hand_size_px"]
        scale = detail["crop_side_px"] / float(IMAGE_SIZE)
        errors = [
            (float(error) * scale) / hand_size
            for error in scored["_joint_errors_by_index"].values()
        ]
        normalized_errors.extend(errors)
        eligible_count += len(errors)
        for alpha in VERA_PCK_ALPHAS:
            normalized_pck_hits[alpha] += sum(error <= alpha for error in errors)

    if not normalized_errors:
        return {
            "status": "NO_HAND_SCALE",
            "hands_with_scale": hands_with_scale,
            "hands_without_scale": hands_without_scale,
            "labelled_joint_count": 0,
            "normalized_mpjpe": None,
            "pck": {},
        }
    return {
        "status": "MEASURED",
        "aggregation": "micro_over_all_labelled_keypoints_with_resolved_hand_scale",
        "hands_with_scale": hands_with_scale,
        "hands_without_scale": hands_without_scale,
        "labelled_joint_count": eligible_count,
        "normalized_mpjpe": statistics.fmean(normalized_errors),
        "pck": {
            f"{alpha:.2f}": {
                "correct": normalized_pck_hits[alpha],
                "eligible": eligible_count,
                "percent": normalized_pck_hits[alpha] / eligible_count * 100.0,
            }
            for alpha in VERA_PCK_ALPHAS
        },
        "hand_size_definition": (
            "Euclidean distance between source-frame wrist landmark 0 and middle MCP landmark 9; "
            "when unavailable, mean for the same video and side, then global mean for the same side."
        ),
        "interpretation": (
            "This is normalized landmark accuracy conditional on keypoint-derived oracle crops. "
            "It is not full-frame detector recall, detector box accuracy, or end-to-end tracking."
        ),
    }


def summarize_errors(errors: Sequence[float]) -> dict:
    """Return stable pixel/PCK metrics for a non-empty error population."""
    if not errors:
        return {"labelled_joint_count": 0, "status": "NO_LABELS"}
    ordered = sorted(float(value) for value in errors)
    p95_index = max(0, math.ceil(0.95 * len(ordered)) - 1)
    return {
        "labelled_joint_count": len(ordered),
        "mean_error_px": statistics.fmean(ordered),
        "median_error_px": statistics.median(ordered),
        "p95_error_px": ordered[p95_index],
        "max_error_px": ordered[-1],
        "pck_2px_percent": sum(value <= 2.0 for value in ordered) / len(ordered) * 100.0,
        "pck_4px_percent": sum(value <= 4.0 for value in ordered) / len(ordered) * 100.0,
        "pck_8px_percent": sum(value <= 8.0 for value in ordered) / len(ordered) * 100.0,
    }


def aggregate_scores(
    per_sample: list[dict],
    visibility_semantics: str = "coco_visibility",
) -> dict:
    errors = [value for sample in per_sample for value in sample["_joint_errors_px"]]
    if not errors:
        raise ValueError("No labelled joints were available for evaluation.")
    per_joint: dict[str, dict] = {}
    for index, name in enumerate(KEYPOINT_NAMES):
        joint_values = [
            sample["_joint_errors_by_index"][index]
            for sample in per_sample
            if index in sample["_joint_errors_by_index"]
        ]
        per_joint[name] = summarize_errors(joint_values)

    if visibility_semantics == "unstratified_annotated_points":
        by_visibility = {
            "status": "NOT_AVAILABLE",
            "reason": (
                "The source dataset does not provide per-keypoint visible/occluded categories; "
                "all non-null coordinates are scored together."
            ),
        }
        interpretation = {
            "visibility_0": "Unlabelled joints; excluded from all error and PCK metrics.",
            "visibility_2": "Annotated point included in the unstratified score; this is not an upstream visibility label.",
            "visibility_strata": "NOT_AVAILABLE: the source dataset has no visibility/occlusion classes.",
        }
    elif visibility_semantics == "coco_visibility":
        by_visibility = {}
        for visibility, label in ((1, "labelled_occluded"), (2, "visible")):
            values = [
                error for sample in per_sample
                for error in sample.get("_visibility_errors", {}).get(visibility, [])
            ]
            by_visibility[label] = summarize_errors(values)
        interpretation = {
            "visibility_1": "Labelled but occluded joints; reported separately and included in overall metrics.",
            "visibility_2": "Visible joints; reported separately and included in overall metrics.",
            "visibility_0": "Unlabelled joints; excluded from all error and PCK metrics.",
        }
    else:
        raise ValueError(f"Unsupported visibility semantics: {visibility_semantics!r}")

    return {
        "sample_count": len(per_sample),
        **summarize_errors(errors),
        "per_joint": per_joint,
        "by_visibility": by_visibility,
        "interpretation": interpretation,
    }


def run_evaluation(model_path: Path, images_dir: Path, manifest_path: Path, report_path: Path, num_threads: int = 4) -> dict:
    if num_threads < 1:
        raise ValueError("num_threads must be positive.")
    document = json.loads(manifest_path.read_text(encoding="utf-8"))
    samples = validate_manifest(document)
    validate_sample_files(samples, images_dir)

    tool_dir = Path(__file__).resolve().parent
    if str(tool_dir) not in sys.path:
        sys.path.insert(0, str(tool_dir))
    from export_rtmpose_hand_int8 import decoded_coordinates, load_crop, run_litert, tensor_record
    from validate_model import audit_operator_graph

    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError as exc:
        raise RuntimeError("Install the pinned ai-edge-litert runtime to evaluate the model.") from exc

    if not model_path.is_file():
        raise FileNotFoundError(model_path)
    interpreter = Interpreter(model_path=str(model_path), num_threads=num_threads)
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    if len(inputs) != 1 or [int(x) for x in inputs[0]["shape"]] != [1, 3, 256, 256]:
        raise RuntimeError("Model input must be exactly [1,3,256,256].")
    if len(outputs) != 2 or any([int(x) for x in item["shape"]] != [1, 21, 512] for item in outputs):
        raise RuntimeError("Model outputs must be ordered SimCC X/Y tensors [1,21,512].")
    for label, detail in [("input", inputs[0]), ("simcc_x", outputs[0]), ("simcc_y", outputs[1])]:
        record = tensor_record(detail)
        if record["dtype"] not in {"int8", "uint8"} or not record["has_valid_affine_quantization"]:
            raise RuntimeError(
                f"Ground-truth INT8 evaluator requires valid affine integer {label} quantization metadata."
            )
    graph_audit = audit_operator_graph(interpreter)
    if graph_audit.get("status") != "FULL_INTEGER_GRAPH_PASS":
        raise RuntimeError(
            "Model failed full-integer operator audit: "
            + json.dumps(graph_audit.get("errors", []), sort_keys=True)
        )

    per_sample = []
    sample_summaries = []
    root = images_dir.resolve()
    for sample in samples:
        image_path = (root / sample["image"]).resolve()
        image = load_crop(image_path)
        simcc = run_litert(interpreter, image)
        predicted = decoded_coordinates(*simcc).tolist()
        scored = score_sample(predicted, sample["keypoints"])
        per_sample.append(scored)
        sample_summary = {
            "image": sample["image"],
            "image_sha256": sample["image_sha256"],
            "labelled_joint_count": scored["labelled_joint_count"],
            "mean_error_px": scored["mean_error_px"],
            "pck_4px_percent": scored["pck_4px_percent"],
            "max_error_px": scored["max_error_px"],
            "vera_hand_scale_metrics": summarize_vera_hand_scale_metrics(scored, sample),
        }
        for field in (
            "source_image_id", "source_annotation_id", "source_image_url",
            "image_license_id", "image_license_name", "image_license_url",
            "hand_side", "source_video_id", "source_frame", "source_frame_sha256",
            "source_hand_index", "bbox_source", "bbox_xyxy_pixels",
            "in_frame_keypoint_count", "labelled_keypoint_count", "dropped_keypoint_count",
            "hand_size_px", "hand_size_source", "crop_side_px",
        ):
            if field in sample:
                sample_summary[field] = sample[field]
        sample_summaries.append(sample_summary)

    report = {
        "schema_version": 1,
        "status": "SMOKE_EVALUATOR_PLUMBING_ONLY" if document.get("smoke_only", False) else "GROUND_TRUTH_MEASUREMENT_ONLY",
        "smoke_only": document.get("smoke_only", False),
        "runtime_eligible": False,
        "evaluation_type": "labelled_21_keypoint_accuracy",
        "runtime_provider": "LiteRT CPU interpreter",
        "dataset": document["dataset"],
        "split": document["split"],
        "coordinate_space": document["coordinate_space"],
        "visibility_semantics": document.get("visibility_semantics", "coco_visibility"),
        "keypoint_names": list(KEYPOINT_NAMES),
        "model": str(model_path.resolve()),
        "model_sha256": sha256_file(model_path),
        "manifest_sha256": sha256_file(manifest_path),
        "operator_graph_audit": {
            "status": graph_audit["status"],
            "operator_count": graph_audit["operator_count"],
            "float_compute_operator_count": graph_audit["float_compute_operator_count"],
        },
        "metrics": aggregate_scores(
            per_sample,
            visibility_semantics=document.get("visibility_semantics", "coco_visibility"),
        ),
        "vera_hand_scale_metrics": aggregate_vera_hand_scale_metrics(per_sample, samples),
        "samples": sample_summaries,
        "limitations": ([
            "This is a synthetic CI plumbing fixture with arbitrary dummy landmarks. Its error/PCK values are meaningless and MUST NOT be used as an accuracy result."
        ] if document.get("smoke_only", False) else []) + [
            "The input images must already be exact 256x256 hand crops with ground-truth points transformed into the same crop coordinate space.",
            ("The source dataset does not define per-keypoint visibility/occlusion classes; visibility-stratified metrics are unavailable."
             if document.get("visibility_semantics") == "unstratified_annotated_points"
             else "Only keypoints with visibility 1 or 2 contribute to metrics."),
            "VERA hand-scale PCK thresholds use wrist-to-middle-MCP source-frame distance with per-video/side and global/side fallbacks; scale-less hands are explicitly excluded from normalized metrics.",
            "No acceptance threshold is implied by this report; thresholds must be justified for the intended application.",
            "This CPU measurement does not prove QNN HTP/DSP placement, sustained FPS, thermals, or Android device compatibility.",
            "A declared dataset license is recorded, not legally adjudicated by this tool.",
        ],
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--images-dir", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--num-threads", type=int, default=4)
    args = parser.parse_args()
    try:
        report = run_evaluation(
            args.model, args.images_dir, args.manifest, args.report, args.num_threads
        )
        print(json.dumps(report, indent=2))
        return 0
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
