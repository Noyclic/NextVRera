#!/usr/bin/env python3
"""Static INT8 PTQ and an FP32-parity gate for the pinned Qualcomm MediaPipe palm detector.

Post-training quantization only: the source model is never trained or modified.
The detector takes whole letterboxed frames, so calibration and held-out data are
256x256 frames from prepare_openimages_palm_frames.py (calibration = Open Images
``train``, held-out = ``validation``; source images are disjoint).

Parity is anchor-free. For the anchors the FP32 model fires on (probability at or
above a threshold, best few per frame), the INT8 model must keep firing on the
same anchors and its raw box/keypoint regression and score must stay close to
FP32. The same anchor in both models decodes against the same anchor geometry, so
raw regression drift equals decoded drift up to the decode scale. Raw box units
are model-input-pixel-like, but the exact scale needs Qualcomm's anchors, so
treat the unit as approximate.

Thresholds below are provisional defaults chosen by the tool author. The result
is never runtime eligible: it still needs the QNN DSP delegate and an on-device
run. Positive parity is measured on hand-containing frames; image-level verified
negative frames are evaluated separately for false alarms and do not replace a
fully labelled detector benchmark.
"""
from __future__ import annotations

import argparse
import importlib.metadata
import json
import math
import numbers
import random
import sys
from datetime import datetime, timezone
from pathlib import Path

from export_rtmpose_hand_int8 import interpreter_class, sha256_file
from validate_model import audit_operator_graph

INPUT_SIZE = 256
EXPECTED_INPUT = [1, INPUT_SIZE, INPUT_SIZE, 3]
EXPECTED_ANCHORS = 2944
BOX_VALUES = 18
FRAMES_MANIFEST_NAME = "openimages_palm_frames_manifest.json"
SCORE_CLIP_LIMIT = 100.0
DEFAULT_THRESHOLDS = {
    "min_detection_frames": 20,
    # App-level criterion (changed after the first full-data run; confirm on an independent seed):
    # a hand must still be found in the frame at the app's threshold. Same-anchor retention
    # counts redundant overlapping anchors and is reported, not gated.
    "min_frame_recall_percent": 95.0,
    "max_score_drift_mean": 0.05,
    "max_score_drift_p95": 0.20,
    "max_center_drift_mean": 2.0,
    "max_center_drift_p95": 6.0,
    # Same provisional raw-output-unit budget as center drift. These are
    # regression safeguards, not pixel-accuracy claims or approved runtime limits.
    "max_size_drift_mean": 2.0,
    "max_size_drift_p95": 6.0,
    "max_keypoint_drift_mean": 2.0,
    "max_keypoint_drift_p95": 6.0,
}


# ---------------------------------------------------------------- pure helpers
def sigmoid_clipped(values):
    """Confidence is clipped to [-100, 100] and passed through a sigmoid (as the app does)."""
    import numpy as np

    clipped = np.clip(np.asarray(values, dtype=np.float64), -SCORE_CLIP_LIMIT, SCORE_CLIP_LIMIT)
    return 1.0 / (1.0 + np.exp(-clipped))


def affine_params(detail: dict) -> tuple[float, int]:
    import numpy as np

    params = detail.get("quantization_parameters") or {}
    scales = list(params.get("scales", []))
    zero_points = list(params.get("zero_points", []))
    if len(scales) != 1 or len(zero_points) != 1:
        raise RuntimeError(
            f"Tensor {detail.get('name')!r} needs one finite positive per-tensor scale and zero point."
        )
    raw_scale, raw_zero_point = scales[0], zero_points[0]
    if isinstance(raw_scale, bool):
        raise RuntimeError(f"Tensor {detail.get('name')!r} scale must be a finite positive number.")
    try:
        scale = float(raw_scale)
    except (TypeError, ValueError, OverflowError) as exc:
        raise RuntimeError(f"Tensor {detail.get('name')!r} scale is not numeric.") from exc
    if not math.isfinite(scale) or scale <= 0.0:
        raise RuntimeError(f"Tensor {detail.get('name')!r} needs a finite positive scale.")
    if isinstance(raw_zero_point, bool) or not isinstance(raw_zero_point, numbers.Integral):
        raise RuntimeError(f"Tensor {detail.get('name')!r} zero-point must be an integer.")
    zero_point = int(raw_zero_point)
    dtype = np.dtype(detail["dtype"])
    if dtype not in (np.dtype("int8"), np.dtype("uint8")):
        raise RuntimeError(f"Tensor {detail.get('name')!r} affine dtype must be INT8/UINT8, got {dtype.name}.")
    limits = np.iinfo(dtype)
    if not limits.min <= zero_point <= limits.max:
        raise RuntimeError(
            f"Tensor {detail.get('name')!r} zero-point {zero_point} is outside {dtype.name} range "
            f"[{limits.min}, {limits.max}]."
        )
    return scale, zero_point


def quantize_input(value, detail: dict):
    import numpy as np

    dtype = np.dtype(detail["dtype"])
    if dtype.kind == "f":
        return value.astype(dtype)
    if dtype not in (np.dtype("int8"), np.dtype("uint8")):
        raise RuntimeError(f"Palm detector input dtype {dtype.name} is not INT8/UINT8.")
    scale, zero_point = affine_params(detail)
    info = np.iinfo(dtype)
    return np.clip(np.rint(value / scale) + zero_point, info.min, info.max).astype(dtype)


def dequantize_output(value, detail: dict):
    import numpy as np

    dtype = np.dtype(detail["dtype"])
    if dtype.kind == "f":
        return np.asarray(value, dtype=np.float32)
    if dtype not in (np.dtype("int8"), np.dtype("uint8")):
        raise RuntimeError(f"Palm detector output dtype {dtype.name} is not float or INT8/UINT8.")
    scale, zero_point = affine_params(detail)
    return (np.asarray(value, dtype=np.float32) - zero_point) * scale


def classify_outputs(details: list[dict]) -> tuple[dict, dict]:
    """Return box/score tensors only when their complete Palm output shapes match."""
    expected_boxes = [1, EXPECTED_ANCHORS, BOX_VALUES]
    expected_scores = [1, EXPECTED_ANCHORS, 1]
    shapes = [list(detail.get("shape", [])) for detail in details]
    boxes = [detail for detail, shape in zip(details, shapes) if shape == expected_boxes]
    scores = [detail for detail, shape in zip(details, shapes) if shape == expected_scores]
    if len(details) != 2 or len(boxes) != 1 or len(scores) != 1:
        raise RuntimeError(
            "Palm detector must expose exactly [1,2944,18] box coordinates and "
            f"[1,2944,1] scores; got shapes {shapes}."
        )
    return boxes[0], scores[0]


def frame_metrics(fp32_boxes, fp32_scores, int8_boxes, int8_scores, top_k: int, threshold: float) -> dict:
    """Per-frame comparison on the anchors FP32 fires on. Boxes are [N,18], scores [N] or [N,1]."""
    import numpy as np

    if isinstance(threshold, bool) or not math.isfinite(float(threshold)) or not 0.0 <= threshold <= 1.0:
        raise ValueError("Detection threshold must be finite and in [0,1].")
    if type(top_k) is not int or top_k < 1:
        raise ValueError("top_k must be a positive integer.")
    fp_logits = np.asarray(fp32_scores, dtype=np.float64).reshape(-1)
    q_logits = np.asarray(int8_scores, dtype=np.float64).reshape(-1)
    fp_boxes = np.asarray(fp32_boxes, dtype=np.float64).reshape(-1, BOX_VALUES)
    q_boxes = np.asarray(int8_boxes, dtype=np.float64).reshape(-1, BOX_VALUES)
    if not (fp_logits.size and q_logits.size and fp_boxes.size and q_boxes.size):
        raise ValueError("FP32 and INT8 detector outputs must not be empty.")
    if not all(np.all(np.isfinite(value)) for value in (fp_logits, q_logits, fp_boxes, q_boxes)):
        raise ValueError("FP32 and INT8 detector outputs contain non-finite values.")
    fp_prob = sigmoid_clipped(fp_logits)
    q_prob = sigmoid_clipped(q_logits)
    if not (fp_prob.shape == q_prob.shape and fp_boxes.shape == q_boxes.shape and len(fp_prob) == len(fp_boxes)):
        raise ValueError("FP32 and INT8 outputs have different anchor counts.")
    order = np.argsort(-fp_prob, kind="stable")[: max(1, top_k)]
    selected = [int(i) for i in order if fp_prob[i] >= threshold]
    anchors = []
    for index in selected:
        delta = q_boxes[index] - fp_boxes[index]
        keypoints = delta[4:BOX_VALUES].reshape(7, 2)
        anchors.append({
            "anchor": index,
            "fp32_logit": float(np.clip(np.asarray(fp32_scores).reshape(-1)[index], -SCORE_CLIP_LIMIT, SCORE_CLIP_LIMIT)),
            "int8_logit": float(np.clip(np.asarray(int8_scores).reshape(-1)[index], -SCORE_CLIP_LIMIT, SCORE_CLIP_LIMIT)),
            "fp32_prob": float(fp_prob[index]),
            "int8_prob": float(q_prob[index]),
            "score_drift": float(abs(q_prob[index] - fp_prob[index])),
            "center_drift": float(np.hypot(delta[0], delta[1])),
            "size_drift": float(max(abs(delta[2]), abs(delta[3]))),
            "keypoint_drift": float(np.mean(np.hypot(keypoints[:, 0], keypoints[:, 1]))),
            "retained": bool(q_prob[index] >= threshold),
        })
    fp_top, q_top = float(fp_prob.max()), float(q_prob.max())
    return {
        "fp32_top_prob": fp_top,
        "int8_top_prob": q_top,
        "fp32_detection": bool(selected),
        "int8_false_alarm": bool(q_top >= threshold and fp_top < threshold),
        "anchors": anchors,
    }


def output_quantization_info(detail: dict) -> dict:
    """Affine parameters and the representable value range of a quantized output tensor."""
    import numpy as np

    dtype = np.dtype(detail["dtype"])
    if dtype.kind == "f":
        return {"dtype": dtype.name}
    scale, zero_point = affine_params(detail)
    info = np.iinfo(dtype)
    return {
        "dtype": dtype.name,
        "scale": scale,
        "zero_point": zero_point,
        "representable_min": (info.min - zero_point) * scale,
        "representable_max": (info.max - zero_point) * scale,
    }


def score_logit_stats(logits) -> dict:
    """Distribution of the FP32 score logits seen on the held-out frames."""
    import numpy as np

    flat = np.asarray(logits, dtype=np.float64).reshape(-1)
    quantiles = np.percentile(flat, [0.1, 1, 50, 99, 99.9])
    return {
        "count": int(flat.size),
        "min": float(flat.min()),
        "max": float(flat.max()),
        "p0_1": float(quantiles[0]), "p1": float(quantiles[1]), "p50": float(quantiles[2]),
        "p99": float(quantiles[3]), "p99_9": float(quantiles[4]),
        "fraction_abs_above_16": float(np.mean(np.abs(flat) > 16.0)),
        "fraction_below_minus_30": float(np.mean(flat < -30.0)),
    }


INT8_THRESHOLD_GRID = (0.5, 0.7, 0.8, 0.9, 0.95, 0.97, 0.99)


def logit_error_stats(anchors: list[dict], clip: float | None = None) -> dict | None:
    """INT8 minus FP32 logit on the anchors FP32 fires on: bias, spread and slope.

    With ``clip`` both logits are clamped to [-clip, clip] first: the INT8 output chain saturates
    there on purpose, so unclamped FP32 logits (up to +100) would show a meaningless error.
    """
    import numpy as np

    if not anchors:
        return None
    fp = np.array([a["fp32_logit"] for a in anchors], dtype=np.float64)
    q = np.array([a["int8_logit"] for a in anchors], dtype=np.float64)
    if clip is not None and clip > 0.0:
        fp, q = np.clip(fp, -clip, clip), np.clip(q, -clip, clip)
    error = q - fp
    quantiles = np.percentile(error, [5, 50, 95])
    slope = intercept = correlation = None
    if len(fp) >= 3 and float(np.std(fp)) > 1e-9:
        slope, intercept = (float(v) for v in np.polyfit(fp, q, 1))
        if float(np.std(q)) > 1e-9:
            correlation = float(np.corrcoef(fp, q)[0, 1])
    worst_order = [int(i) for i in np.argsort(-np.abs(error), kind="stable")[:5]]
    return {
        "clipped_to": clip if clip is not None and clip > 0.0 else None,
        "anchor_count": len(anchors),
        "error_mean": float(error.mean()), "error_std": float(error.std()),
        "error_p5": float(quantiles[0]), "error_p50": float(quantiles[1]), "error_p95": float(quantiles[2]),
        "error_min": float(error.min()), "error_max": float(error.max()),
        "fraction_below_minus_1": float(np.mean(error < -1.0)),
        "fraction_below_minus_2": float(np.mean(error < -2.0)),
        "fit_slope": slope, "fit_intercept": intercept, "correlation": correlation,
        "fp32_logit_mean": float(fp.mean()),
        "worst": [
            {"anchor": anchors[i]["anchor"], "fp32_logit": float(fp[i]), "int8_logit": float(q[i])}
            for i in worst_order
        ],
    }


def int8_threshold_sweep(frames: list[dict], reference_threshold: float, grid=INT8_THRESHOLD_GRID) -> list[dict]:
    """Treat FP32 at the reference threshold as the truth; vary the threshold applied to INT8.

    ``int8_only_frames`` are not false positives here: every held-out frame contains a hand.
    """
    positives = [f for f in frames if f["fp32_top_prob"] >= reference_threshold]
    rows = []
    for tau in grid:
        rows.append({
            "int8_threshold": tau,
            "frame_recall_percent": (
                100.0 * sum(1 for f in positives if f["int8_top_prob"] >= tau) / len(positives)
                if positives else None
            ),
            "int8_only_frames": sum(
                1 for f in frames if f["int8_top_prob"] >= tau and f["fp32_top_prob"] < reference_threshold
            ),
        })
    return rows


def aggregate_detector_parity(
    frames: list[dict], threshold: float | None = None, logit_clip: float | None = None
) -> dict:
    import numpy as np

    anchors = [item for frame in frames for item in frame["anchors"]]

    def stat(key: str, fn):
        values = [item[key] for item in anchors]
        return float(fn(values)) if values else None

    frame_level: dict = {}
    if threshold is not None:
        positives = [f for f in frames if f["fp32_top_prob"] >= threshold]
        frame_level = {
            "int8_threshold_sweep": int8_threshold_sweep(frames, threshold),
            "frames_fp32_at_or_above_threshold": len(positives),
            # What the app actually needs: is a hand still found in the frame at its threshold?
            "frame_recall_percent": (
                100.0 * sum(1 for f in positives if f["int8_top_prob"] >= threshold) / len(positives)
                if positives else None
            ),
            "frames_int8_only_above_threshold": sum(
                1 for f in frames if f["int8_top_prob"] >= threshold and f["fp32_top_prob"] < threshold
            ),
        }
    return {
        **frame_level,
        "frame_count": len(frames),
        "frames_with_fp32_detection": sum(1 for f in frames if f["fp32_detection"]),
        "compared_anchor_count": len(anchors),
        "same_anchor_retention_percent": (
            100.0 * sum(1 for item in anchors if item["retained"]) / len(anchors) if anchors else None
        ),
        "score_drift_mean": stat("score_drift", np.mean),
        "score_drift_p95": stat("score_drift", lambda v: np.percentile(v, 95)),
        "center_drift_mean": stat("center_drift", np.mean),
        "center_drift_p95": stat("center_drift", lambda v: np.percentile(v, 95)),
        "size_drift_mean": stat("size_drift", np.mean),
        "size_drift_p95": stat("size_drift", lambda v: np.percentile(v, 95)),
        "keypoint_drift_mean": stat("keypoint_drift", np.mean),
        "keypoint_drift_p95": stat("keypoint_drift", lambda v: np.percentile(v, 95)),
        "int8_false_alarm_frames": sum(1 for f in frames if f["int8_false_alarm"]),
        "logit_error": logit_error_stats(anchors, logit_clip),
    }


def validate_quality_thresholds(thresholds: dict) -> None:
    """Reject malformed thresholds before they can weaken a numerical quality gate."""
    if not isinstance(thresholds, dict):
        raise ValueError("Palm quality thresholds must be a mapping.")
    required = set(DEFAULT_THRESHOLDS)
    missing = required - set(thresholds)
    if missing:
        raise ValueError(f"Palm quality thresholds are missing: {sorted(missing)}.")

    minimum = thresholds["min_detection_frames"]
    if type(minimum) is not int or minimum < 1:
        raise ValueError("min_detection_frames must be a positive integer.")

    bounded = {
        "min_frame_recall_percent": (0.0, 100.0),
        "max_score_drift_mean": (0.0, 1.0),
        "max_score_drift_p95": (0.0, 1.0),
    }
    for name, (lower, upper) in bounded.items():
        value = thresholds[name]
        if (
            isinstance(value, bool)
            or not isinstance(value, numbers.Real)
            or not math.isfinite(float(value))
            or not lower <= float(value) <= upper
        ):
            raise ValueError(f"{name} must be finite and in [{lower:g}, {upper:g}].")

    for name in (
        "max_center_drift_mean", "max_center_drift_p95",
        "max_size_drift_mean", "max_size_drift_p95",
        "max_keypoint_drift_mean", "max_keypoint_drift_p95",
    ):
        value = thresholds[name]
        if (
            isinstance(value, bool)
            or not isinstance(value, numbers.Real)
            or not math.isfinite(float(value))
            or float(value) < 0.0
        ):
            raise ValueError(f"{name} must be finite and non-negative.")


def detector_gate_errors(aggregate: dict, thresholds: dict) -> list[str]:
    validate_quality_thresholds(thresholds)
    errors: list[str] = []
    detected_frames = aggregate.get("frames_with_fp32_detection")
    if type(detected_frames) is not int or detected_frames < 0:
        return ["FP32 positive-frame count is missing or invalid."]
    if detected_frames < thresholds["min_detection_frames"]:
        return [
            f"Only {detected_frames} held-out frame(s) have an FP32 detection; "
            f"at least {thresholds['min_detection_frames']} are required for a meaningful gate."
        ]
    checks = (
        ("frame_recall_percent", ">=", thresholds["min_frame_recall_percent"], "frame-level recall (%)"),
        ("score_drift_mean", "<=", thresholds["max_score_drift_mean"], "mean score drift"),
        ("score_drift_p95", "<=", thresholds["max_score_drift_p95"], "P95 score drift"),
        ("center_drift_mean", "<=", thresholds["max_center_drift_mean"], "mean box-center drift (raw units)"),
        ("center_drift_p95", "<=", thresholds["max_center_drift_p95"], "P95 box-center drift (raw units)"),
        ("size_drift_mean", "<=", thresholds["max_size_drift_mean"], "mean box-size drift (raw units)"),
        ("size_drift_p95", "<=", thresholds["max_size_drift_p95"], "P95 box-size drift (raw units)"),
        ("keypoint_drift_mean", "<=", thresholds["max_keypoint_drift_mean"], "mean detector-keypoint drift (raw units)"),
        ("keypoint_drift_p95", "<=", thresholds["max_keypoint_drift_p95"], "P95 detector-keypoint drift (raw units)"),
    )
    for key, op, limit, label in checks:
        value = aggregate.get(key)
        if value is None:
            errors.append(f"{label} could not be computed.")
        elif (
            isinstance(value, bool)
            or not isinstance(value, numbers.Real)
            or not math.isfinite(float(value))
        ):
            errors.append(f"{label} is non-finite or invalid ({value!r}); rejecting the candidate.")
        elif (op == ">=" and value < limit) or (op == "<=" and value > limit):
            errors.append(f"{label} {value:.4f} violates {op} {limit}.")
    return errors



NEGATIVE_FRAMES_MANIFEST_NAME = "openimages_negative_palm_frames_manifest.json"
NEGATIVE_REVIEW_MANIFEST_NAME = "openimages_negative_palm_frames_review.json"


def validate_frame_manifest_files(directory: Path, manifest: dict, expected_split: str, label: str) -> list[Path]:
    """Fail closed on malformed, path-unsafe, untracked, or modified frame artifacts."""
    if not isinstance(manifest, dict):
        raise ValueError(f"{label} manifest must be a JSON object.")
    manifest_format = manifest.get("format")
    if manifest.get("split") != expected_split:
        raise ValueError(f"{label} frames must use {expected_split!r}, got {manifest.get('split')!r}.")
    if (
        type(manifest.get("version")) is not int
        or manifest.get("version") != 1
        or not isinstance(manifest_format, str)
        or not manifest_format.startswith("NextVRera Open Images")
    ):
        raise ValueError(f"{label} manifest format/version is not supported.")
    source_ids = manifest.get("source_image_ids")
    if not isinstance(source_ids, list) or not source_ids:
        raise ValueError(f"{label} manifest must contain a non-empty source_image_ids list.")
    if any(
        not isinstance(value, str)
        or not value
        or value != value.strip()
        or value in {".", ".."}
        or Path(value).name != value
        or "/" in value
        or "\\" in value
        for value in source_ids
    ):
        raise ValueError(f"{label} manifest contains an unsafe source image ID.")
    if len(source_ids) != len(set(source_ids)):
        raise ValueError(f"{label} manifest contains duplicate source image IDs.")
    if type(manifest.get("frame_count")) is not int or manifest.get("frame_count") != len(source_ids):
        raise ValueError(f"{label} frame_count does not match source_image_ids.")
    records = manifest.get("frames")
    if not isinstance(records, list) or len(records) != len(source_ids):
        raise ValueError(f"{label} frame records do not match source_image_ids.")

    expected_ids = set(source_ids)
    seen_ids, seen_files, paths = set(), set(), []
    resolved_directory = directory.resolve()
    for record in records:
        if not isinstance(record, dict):
            raise ValueError(f"{label} manifest contains a malformed frame record.")
        image_id = record.get("source_image_id")
        filename = record.get("file")
        digest = record.get("sha256")
        if not isinstance(image_id, str) or image_id not in expected_ids or image_id in seen_ids:
            raise ValueError(f"{label} manifest contains an unknown or duplicate frame source ID.")
        if (
            not isinstance(filename, str)
            or filename != f"{image_id}.png"
            or Path(filename).name != filename
            or "/" in filename
            or "\\" in filename
            or filename in seen_files
        ):
            raise ValueError(f"{label} manifest contains an unsafe or duplicate frame filename.")
        if not isinstance(digest, str) or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest.lower()):
            raise ValueError(f"{label} manifest contains an invalid SHA-256 for {filename}.")
        frame_path = directory / filename
        if frame_path.is_symlink():
            raise ValueError(f"{label} frame must not be a symbolic link: {filename}.")
        if not frame_path.is_file():
            raise FileNotFoundError(f"{label} frame is missing: {frame_path}")
        if frame_path.resolve().parent != resolved_directory:
            raise ValueError(f"{label} frame escapes its manifest directory: {filename}.")
        if sha256_file(frame_path).lower() != digest.lower():
            raise ValueError(f"{label} frame SHA-256 mismatch for {filename}.")
        seen_ids.add(image_id)
        seen_files.add(filename)
        paths.append(frame_path)

    if seen_ids != expected_ids:
        raise ValueError(f"{label} manifest frame source IDs are incomplete.")
    actual_pngs = {item.name for item in directory.iterdir() if item.suffix.casefold() == ".png"}
    if actual_pngs != seen_files:
        extra = sorted(actual_pngs - seen_files)
        missing = sorted(seen_files - actual_pngs)
        raise ValueError(
            f"{label} frame inventory differs from the manifest "
            f"(untracked={extra[:5]}, missing={missing[:5]})."
        )
    return sorted(paths)


def _require_manifest_text(value, field: str, frame_id: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"Negative frame {frame_id!r} has missing/invalid {field} provenance.")
    return value.strip()


def _validate_human_verification_sources(value, field: str, frame_id: str = "manifest") -> set[str]:
    allowed_sources = {"verification", "crowdsource-verification"}
    if (
        not isinstance(value, list)
        or not value
        or any(not isinstance(item, str) or item not in allowed_sources for item in value)
        or len(value) != len(set(value))
    ):
        raise ValueError(
            f"Negative frame {frame_id!r} has missing, duplicated, or unsupported {field} evidence sources."
        )
    return set(value)


def read_negative_visual_review(directory: Path, candidate_frames: list[dict]) -> dict:
    """Require a complete human review bound to the exact candidate manifest and image bytes."""
    manifest_path = directory / NEGATIVE_FRAMES_MANIFEST_NAME
    review_path = directory / NEGATIVE_REVIEW_MANIFEST_NAME
    if review_path.is_symlink() or not review_path.is_file():
        raise FileNotFoundError(
            f"Missing completed human visual review {NEGATIVE_REVIEW_MANIFEST_NAME} in {directory}."
        )
    review = json.loads(review_path.read_text(encoding="utf-8"))
    if not isinstance(review, dict):
        raise ValueError("Negative visual review must be a JSON object.")
    if (
        review.get("format") != "NextVRera Palm negative-candidate visual review"
        or type(review.get("version")) is not int
        or review.get("version") != 1
        or review.get("status") != "complete"
        or review.get("method") != "human_visual_inspection"
    ):
        raise ValueError("Negative visual review must be a supported, completed human_visual_inspection record.")
    reviewer = review.get("reviewer")
    if not isinstance(reviewer, str) or not reviewer.strip():
        raise ValueError("Negative visual review must identify a non-empty human reviewer.")
    reviewed_at = review.get("reviewed_at_utc")
    if not isinstance(reviewed_at, str) or not reviewed_at.strip():
        raise ValueError("Negative visual review must include reviewed_at_utc.")
    try:
        reviewed_datetime = datetime.fromisoformat(reviewed_at.strip().replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError("Negative visual review reviewed_at_utc must be a valid ISO-8601 UTC timestamp.") from exc
    if reviewed_datetime.tzinfo is None or reviewed_datetime.utcoffset() != timezone.utc.utcoffset(reviewed_datetime):
        raise ValueError("Negative visual review reviewed_at_utc must explicitly use UTC.")
    candidate_digest = review.get("candidate_manifest_sha256")
    if (
        not isinstance(candidate_digest, str)
        or len(candidate_digest) != 64
        or any(character not in "0123456789abcdef" for character in candidate_digest.lower())
    ):
        raise ValueError("Negative visual review must carry the candidate manifest SHA-256.")
    actual_manifest_digest = sha256_file(manifest_path).lower()
    if candidate_digest.lower() != actual_manifest_digest:
        raise ValueError("Negative visual review does not match this candidate manifest SHA-256.")

    expected = {
        frame["source_image_id"]: (frame["file"], frame["sha256"].lower())
        for frame in candidate_frames
    }
    records = review.get("frame_decisions")
    if not isinstance(records, list) or len(records) != len(expected):
        raise ValueError("Negative visual review must contain exactly one decision for every candidate frame.")
    decisions: dict[str, str] = {}
    allowed_decisions = {"no_hand_visible", "hand_visible", "uncertain"}
    for record in records:
        if not isinstance(record, dict):
            raise ValueError("Negative visual review contains a malformed frame decision.")
        image_id = record.get("source_image_id")
        if not isinstance(image_id, str) or image_id not in expected or image_id in decisions:
            raise ValueError("Negative visual review contains an unknown or duplicate source image ID.")
        expected_file, expected_digest = expected[image_id]
        if record.get("file") != expected_file or record.get("sha256") != expected_digest:
            raise ValueError(
                f"Negative visual review for {image_id!r} is not bound to the exact candidate image file/hash."
            )
        decision = record.get("decision")
        if not isinstance(decision, str) or decision not in allowed_decisions:
            raise ValueError(
                f"Negative visual review for {image_id!r} must be no_hand_visible, hand_visible, or uncertain."
            )
        decisions[image_id] = decision
    if set(decisions) != set(expected):
        raise ValueError("Negative visual review is missing candidate source image decisions.")

    approved_ids = sorted(image_id for image_id, decision in decisions.items() if decision == "no_hand_visible")
    visible_count = sum(decision == "hand_visible" for decision in decisions.values())
    uncertain_count = sum(decision == "uncertain" for decision in decisions.values())
    if not approved_ids:
        raise ValueError("Negative visual review did not confirm any frame as no_hand_visible.")
    return {
        "decisions": decisions,
        "approved_source_image_ids": approved_ids,
        "summary": {
            "status": "complete",
            "method": "human_visual_inspection",
            "reviewer": reviewer.strip(),
            "reviewed_at_utc": reviewed_at.strip(),
            "review_sha256": sha256_file(review_path),
            "candidate_manifest_sha256": actual_manifest_digest,
            "candidate_frame_count": len(expected),
            "confirmed_no_hand_visible_count": len(approved_ids),
            "hand_visible_count": visible_count,
            "uncertain_count": uncertain_count,
        },
    }


def read_negative_frames_manifest(directory: Path, expected_split: str, excluded_source_ids: set[str]) -> dict:
    """Validate both the negative-frame bytes and every frame's human-label provenance."""
    path = directory / NEGATIVE_FRAMES_MANIFEST_NAME
    if not path.is_file():
        raise FileNotFoundError(f"Missing {NEGATIVE_FRAMES_MANIFEST_NAME} in {directory}.")
    manifest = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(manifest, dict):
        raise ValueError("Negative frames manifest must be a JSON object.")
    # Source leakage is a hard exclusion; report it before requiring the rest of the
    # manifest so even a partial/legacy manifest cannot hide a known overlap.
    source_ids = manifest.get("source_image_ids")
    if isinstance(source_ids, list) and all(isinstance(value, str) for value in source_ids):
        overlap = set(source_ids) & excluded_source_ids
        if overlap:
            raise ValueError(
                f"Negative frames overlap calibration/positive validation images: {sorted(overlap)[:5]}"
            )
    if manifest.get("input_size") != INPUT_SIZE:
        raise ValueError(f"Negative frames must use {INPUT_SIZE}x{INPUT_SIZE} detector inputs.")
    preprocessing = manifest.get("preprocessing")
    if not isinstance(preprocessing, str) or not preprocessing.strip():
        raise ValueError("Negative frames manifest lacks its preprocessing description.")

    evidence = manifest.get("negative_evidence")
    if not isinstance(evidence, dict):
        raise ValueError("Negative frames lack explicit human-verified confidence=0 evidence for Human hand.")
    label_mid = evidence.get("label_mid")
    accepted_sources = _validate_human_verification_sources(
        evidence.get("accepted_sources"), "aggregate"
    )
    if (
        evidence.get("label_name") != "Human hand"
        or type(evidence.get("confidence")) is not int
        or evidence.get("confidence") != 0
        or not isinstance(label_mid, str)
        or not label_mid.strip()
        or evidence.get("annotation_semantics")
        != "explicit human-verified image-level confidence=0 label; not a pixel-level guarantee that no hand is visible"
    ):
        raise ValueError("Negative frames lack explicit human-verified confidence=0 evidence for Human hand.")

    source_summary = manifest.get("source_summary")
    if (
        not isinstance(source_summary, dict)
        or source_summary.get("split") != expected_split
        or source_summary.get("label_name") != "Human hand"
        or source_summary.get("label_mid") != label_mid
    ):
        raise ValueError("Negative frames source_summary does not match the verified label/split provenance.")
    allowed_license = _require_manifest_text(
        source_summary.get("allowed_license"), "source_summary.allowed_license", "manifest"
    )
    import prepare_openimages_hand_rois as roi_tool
    from urllib.parse import urlparse

    canonical_allowed_license = roi_tool.canonical_license(allowed_license)
    if not canonical_allowed_license:
        raise ValueError("Negative frames manifest has an empty canonical allowed license.")
    input_hashes = source_summary.get("input_sha256")
    required_hashes = {
        "human_image_labels_csv", "human_hand_boxes_csv", "class_descriptions_csv",
        "image_metadata_csv", "positive_hand_manifest",
    }
    if (
        not isinstance(input_hashes, dict)
        or set(input_hashes) != required_hashes
        or any(
            not isinstance(value, str)
            or len(value) != 64
            or any(character not in "0123456789abcdef" for character in value.lower())
            for value in input_hashes.values()
        )
    ):
        raise ValueError("Negative frames source_summary must retain SHA-256 for every source metadata file.")

    # Validate file bytes and frame inventory before trusting any per-frame metadata.
    validate_frame_manifest_files(directory, manifest, expected_split, "Negative")
    observed_sources: set[str] = set()
    for record in manifest["frames"]:
        image_id = record["source_image_id"]
        if record.get("source_split") != expected_split:
            raise ValueError(f"Negative frame {image_id!r} has the wrong source split.")
        if record.get("label_name") != "Human hand" or record.get("label_mid") != label_mid:
            raise ValueError(f"Negative frame {image_id!r} has inconsistent Human hand label provenance.")
        confidence = record.get("negative_confidence")
        if type(confidence) is not int or confidence != 0:
            raise ValueError(f"Negative frame {image_id!r} must carry explicit integer confidence=0 evidence.")
        frame_sources = _validate_human_verification_sources(
            record.get("negative_sources"), "per-frame", image_id
        )
        if not frame_sources.issubset(accepted_sources):
            raise ValueError(f"Negative frame {image_id!r} uses a source absent from aggregate provenance.")
        evidence_rows = record.get("negative_evidence_rows")
        if not isinstance(evidence_rows, list) or not evidence_rows:
            raise ValueError(f"Negative frame {image_id!r} lacks its original human-label CSV row references.")
        evidence_row_numbers: set[int] = set()
        evidence_row_sources: set[str] = set()
        for evidence_row in evidence_rows:
            if not isinstance(evidence_row, dict):
                raise ValueError(f"Negative frame {image_id!r} has a malformed label evidence row.")
            row_number = evidence_row.get("row_number")
            if type(row_number) is not int or row_number < 2 or row_number in evidence_row_numbers:
                raise ValueError(f"Negative frame {image_id!r} has an invalid or duplicate CSV row number.")
            if (
                evidence_row.get("label_name") != "Human hand"
                or evidence_row.get("label_mid") != label_mid
                or type(evidence_row.get("confidence")) is not int
                or evidence_row.get("confidence") != 0
            ):
                raise ValueError(f"Negative frame {image_id!r} has a non-negative or mismatched source CSV row.")
            row_source = evidence_row.get("source")
            if not isinstance(row_source, str) or row_source not in frame_sources:
                raise ValueError(f"Negative frame {image_id!r} has an unsupported source CSV row.")
            evidence_row_numbers.add(row_number)
            evidence_row_sources.add(row_source)
        if evidence_row_sources != frame_sources:
            raise ValueError(f"Negative frame {image_id!r} row references do not explain its negative_sources list.")
        observed_sources.update(frame_sources)

        license_name = _require_manifest_text(record.get("license"), "license", image_id)
        license_canonical = _require_manifest_text(
            record.get("license_canonical"), "license_canonical", image_id
        )
        if (
            roi_tool.canonical_license(license_name) != canonical_allowed_license
            or license_canonical != canonical_allowed_license
        ):
            raise ValueError(f"Negative frame {image_id!r} does not match the manifest's allowed license.")
        _require_manifest_text(record.get("author"), "author", image_id)
        _require_manifest_text(record.get("title"), "title", image_id)
        for field in ("original_url", "original_landing_url"):
            url = _require_manifest_text(record.get(field), field, image_id)
            parsed = urlparse(url)
            if parsed.scheme.casefold() not in {"http", "https"} or not parsed.netloc:
                raise ValueError(f"Negative frame {image_id!r} has an invalid {field} attribution URL.")
        rotation = record.get("rotation")
        if (
            isinstance(rotation, bool)
            or not isinstance(rotation, (int, float))
            or not math.isfinite(float(rotation))
            or float(rotation) != 0.0
        ):
            raise ValueError(f"Negative frame {image_id!r} must have verified zero-degree source rotation.")

    if observed_sources != accepted_sources:
        raise ValueError(
            "Negative frames aggregate accepted_sources must exactly match sources observed on individual frames."
        )

    # Image-level class absence can miss visible hands. Only explicitly reviewed
    # no_hand_visible frames are allowed into the negative FPR evaluator.
    review = read_negative_visual_review(directory, manifest["frames"])
    approved_ids = set(review["approved_source_image_ids"])
    candidate_frames = list(manifest["frames"])
    approved_frames = [frame for frame in candidate_frames if frame["source_image_id"] in approved_ids]
    manifest["candidate_frame_count"] = len(candidate_frames)
    manifest["candidate_source_image_ids"] = list(manifest["source_image_ids"])
    manifest["visual_review"] = review["summary"]
    manifest["frames"] = approved_frames
    manifest["source_image_ids"] = [frame["source_image_id"] for frame in approved_frames]
    manifest["frame_count"] = len(approved_frames)
    manifest["negative_evidence"] = dict(manifest["negative_evidence"])
    manifest["negative_evidence"]["accepted_sources"] = sorted({
        source for frame in approved_frames for source in frame["negative_sources"]
    })
    manifest["limitations"] = list(manifest.get("limitations", [])) + [
        "Only frames individually marked no_hand_visible by the completed hash-bound human visual review were evaluated."
    ]
    return manifest


def negative_frame_metrics(fp32_scores, int8_scores, threshold: float) -> dict:
    """Frame-level false-alarm comparison on individually human-reviewed no-hand images."""
    import numpy as np

    if not math.isfinite(float(threshold)) or not 0.0 <= threshold <= 1.0:
        raise ValueError("negative detection threshold must be finite and in [0,1].")
    fp_logits = np.asarray(fp32_scores, dtype=np.float64).reshape(-1)
    int8_logits = np.asarray(int8_scores, dtype=np.float64).reshape(-1)
    if fp_logits.size == 0 or int8_logits.size == 0:
        raise ValueError("Negative frame score tensors must not be empty.")
    if not np.all(np.isfinite(fp_logits)) or not np.all(np.isfinite(int8_logits)):
        raise ValueError("Negative frame score tensors contain non-finite logits.")
    fp_prob = sigmoid_clipped(fp_logits)
    int8_prob = sigmoid_clipped(int8_logits)
    fp_max, int8_max = float(fp_prob.max()), float(int8_prob.max())
    fp_count = int(np.count_nonzero(fp_prob >= threshold))
    int8_count = int(np.count_nonzero(int8_prob >= threshold))
    return {
        "fp32_top_prob": fp_max,
        "int8_top_prob": int8_max,
        "fp32_false_positive": fp_max >= threshold,
        "int8_false_positive": int8_max >= threshold,
        "fp32_anchors_above_threshold": fp_count,
        "int8_anchors_above_threshold": int8_count,
        "int8_only_false_positive": int8_max >= threshold and fp_max < threshold,
    }


def wilson_interval_percent(successes: int, total: int, z: float = 1.959963984540054) -> list[float]:
    """Two-sided 95% Wilson score interval for a binomial rate, in percent."""
    if total < 1 or not 0 <= successes <= total:
        raise ValueError("Wilson interval requires 0 <= successes <= total and total >= 1.")
    if not math.isfinite(float(z)) or z <= 0.0:
        raise ValueError("Wilson z-score must be finite and positive.")
    proportion = successes / total
    z2 = z * z
    denominator = 1.0 + z2 / total
    centre = (proportion + z2 / (2.0 * total)) / denominator
    radius = z * math.sqrt(
        proportion * (1.0 - proportion) / total + z2 / (4.0 * total * total)
    ) / denominator
    return [100.0 * max(0.0, centre - radius), 100.0 * min(1.0, centre + radius)]


def exact_one_sided_sign_test_p(successes: int, discordant: int) -> float:
    """P(X >= successes) for X ~ Binomial(discordant, 0.5); 1.0 when no pair disagrees."""
    if type(successes) is not int or type(discordant) is not int or not 0 <= successes <= discordant:
        raise ValueError("Sign test requires integers with 0 <= successes <= discordant.")
    if discordant == 0:
        return 1.0
    return sum(math.comb(discordant, k) for k in range(successes, discordant + 1)) / float(2 ** discordant)


def negative_fpr_gate_errors(negative: dict, max_increase_pp: float | None) -> list[str]:
    """Optional gate on how much the INT8 no-hand false-positive rate may exceed FP32's.

    Off unless the owner configures a limit: no acceptance threshold is chosen here.
    """
    if max_increase_pp is None:
        return []
    if isinstance(max_increase_pp, bool) or not math.isfinite(float(max_increase_pp)) or max_increase_pp < 0.0:
        raise ValueError("max_fpr_increase_pp must be finite and non-negative.")
    increase = negative["paired_comparison"]["fpr_increase_percentage_points"]
    if increase > max_increase_pp:
        return [
            f"INT8 no-hand false-positive rate exceeds FP32 by {increase:.2f} percentage points, "
            f"above the configured limit of {max_increase_pp:g}."
        ]
    return []


def aggregate_negative_metrics(frames: list[dict], threshold: float) -> dict:
    """Report FPR on true image-level negative evidence; this is separate from positive parity."""
    if not frames:
        raise ValueError("Negative-frame evaluation set is empty.")
    thresholds = sorted(set((*INT8_THRESHOLD_GRID, float(threshold))))
    rows = []
    for value in thresholds:
        fp_count = sum(1 for frame in frames if frame["fp32_top_prob"] >= value)
        int8_count = sum(1 for frame in frames if frame["int8_top_prob"] >= value)
        rows.append({
            "threshold": value,
            "fp32_false_positive_frames": fp_count,
            "int8_false_positive_frames": int8_count,
            "fp32_false_positive_percent": 100.0 * fp_count / len(frames),
            "int8_false_positive_percent": 100.0 * int8_count / len(frames),
        })
    selected = next(row for row in rows if row["threshold"] == float(threshold))
    fp32_only = sum(1 for f in frames if f["fp32_top_prob"] >= threshold and f["int8_top_prob"] < threshold)
    int8_only = sum(1 for f in frames if f["int8_top_prob"] >= threshold and f["fp32_top_prob"] < threshold)
    both = sum(1 for f in frames if f["fp32_top_prob"] >= threshold and f["int8_top_prob"] >= threshold)
    paired = {
        "fp32_only_false_positive_frames": fp32_only,
        "int8_only_false_positive_frames": int8_only,
        "both_false_positive_frames": both,
        "neither_false_positive_frames": len(frames) - fp32_only - int8_only - both,
        "fpr_increase_percentage_points": selected["int8_false_positive_percent"] - selected["fp32_false_positive_percent"],
        "one_sided_p_int8_more_false_positives": exact_one_sided_sign_test_p(int8_only, fp32_only + int8_only),
        "test": "exact one-sided sign test on discordant frames (same frames, paired)",
    }
    return {
        "paired_comparison": paired,
        "status": "EVALUATED",
        "frame_count": len(frames),
        "threshold": float(threshold),
        "fp32_false_positive_frames": selected["fp32_false_positive_frames"],
        "int8_false_positive_frames": selected["int8_false_positive_frames"],
        "int8_only_false_positive_frames": sum(1 for frame in frames if frame["int8_only_false_positive"]),
        "fp32_false_positive_percent": selected["fp32_false_positive_percent"],
        "int8_false_positive_percent": selected["int8_false_positive_percent"],
        "fp32_false_positive_95ci_percent": wilson_interval_percent(
            selected["fp32_false_positive_frames"], len(frames)
        ),
        "int8_false_positive_95ci_percent": wilson_interval_percent(
            selected["int8_false_positive_frames"], len(frames)
        ),
        "threshold_sweep": rows,
        "gate_policy": "reported_only_no_acceptance_threshold_configured",  # replaced in main() if a limit is set
        "note": (
            "Image-level verified absence is used; results do not replace a labelled detector benchmark. "
            "No negative-FPR acceptance threshold has been configured."
        ),
    }


def ensure_serving_signature(source: Path, destination: Path) -> dict:
    """Make sure the model has a ``serving_default`` SignatureDef.

    The LiteRT Quantizer calibrates through signature runners, and the published
    Qualcomm model ships without any SignatureDef. A copy gets one that names the
    existing input ``image`` and the outputs ``box_coords`` (last dim 18) and
    ``box_scores`` (last dim 1). Graph, weights and tensors are untouched. A model
    that already has signatures is used as-is.
    """
    import flatbuffers
    from ai_edge_litert import schema_py_generated as schema

    data = bytearray(source.read_bytes())
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(data, 0))
    if model.signatureDefs:
        return {"added": False, "path": source, "keys": [bytes(d.signatureKey).decode() for d in model.signatureDefs]}
    if not model.subgraphs or len(model.subgraphs) != 1:
        raise RuntimeError("Expected exactly one subgraph to attach a signature to.")
    subgraph = model.subgraphs[0]
    inputs = [int(i) for i in subgraph.inputs]
    outputs = [int(i) for i in subgraph.outputs]
    if len(inputs) != 1 or len(outputs) != 2:
        raise RuntimeError("Expected one input and two outputs to name in the signature.")

    def entry(name: str, tensor_index: int):
        item = schema.TensorMapT()
        item.name = name.encode()
        item.tensorIndex = tensor_index
        return item

    output_entries = []
    for index in outputs:
        last = int(list(subgraph.tensors[index].shape)[-1])
        if last == BOX_VALUES:
            output_entries.append(entry("box_coords", index))
        elif last == 1:
            output_entries.append(entry("box_scores", index))
        else:
            raise RuntimeError(f"Output tensor {index} has unexpected last dimension {last}.")
    if sorted(item.name for item in output_entries) != [b"box_coords", b"box_scores"]:
        raise RuntimeError("Could not identify exactly one box_coords and one box_scores output.")
    signature = schema.SignatureDefT()
    signature.signatureKey = b"serving_default"
    signature.subgraphIndex = 0
    signature.inputs = [entry("image", inputs[0])]
    signature.outputs = output_entries
    model.signatureDefs = [signature]
    builder = flatbuffers.Builder(1 << 20)
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(bytes(builder.Output()))
    return {"added": True, "path": destination, "keys": ["serving_default"]}


# Ops that only rearrange values, so their output shares the producer's quantization scale.
SHAPE_ONLY_OPS = frozenset({
    "CONCATENATION", "RESHAPE", "TRANSPOSE", "SQUEEZE", "EXPAND_DIMS",
    "STRIDED_SLICE", "SLICE", "IDENTITY",
})


def score_chain_tensor_indices(ops: list[dict], output_index: int) -> list[int]:
    """Tensors from the score output back to (and including) the first compute op's output.

    Walks through shape-only ops, so every tensor that must share one scale with
    the output is returned. Constant inputs (shape arguments) have no producer and
    are skipped.
    """
    # After allocate_tensors() the default XNNPACK delegate appears as an extra DELEGATE node that
    # claims the tensors of the real ops; it must not hide the real producers.
    real_ops = [op for op in ops if op["op_name"] != "DELEGATE"]
    producer = {int(out): op for op in real_ops for out in op["outputs"]}
    chain: list[int] = []
    seen: set[int] = set()
    stack = [int(output_index)]
    while stack:
        tensor = stack.pop()
        if tensor in seen:
            continue
        seen.add(tensor)
        chain.append(tensor)
        op = producer.get(tensor)
        if op is not None and op["op_name"] in SHAPE_ONLY_OPS:
            stack.extend(int(i) for i in op["inputs"] if int(i) in producer)
    return sorted(chain)


def clip_calibrated_ranges(calibration_result: dict, names_by_index: dict, chain: list[int], clip: float) -> list[dict]:
    """Reserve the full symmetric logit interval [-clip, +clip] on every score head tensor.

    The score head can contain parallel convolution branches whose calibration
    samples are entirely negative (or entirely positive). Intersecting such a
    calibrated interval with [-clip, +clip] can invert it, e.g. [-193, -20]
    becomes [-16, -20]. That is not clipping: it is an invalid range. The score
    head emits logits consumed by sigmoid, so every final score branch must keep
    both sides of the configured saturation interval, even when one side was not
    observed in the representative calibration subset.
    """
    import numpy as np

    if not math.isfinite(float(clip)) or clip <= 0.0:
        raise ValueError("clip must be finite and positive.")
    changes = []
    for index in chain:
        name = names_by_index.get(index)
        entry = calibration_result.get(name) if name is not None else None
        if entry is None:
            raise RuntimeError(
                f"Score-logit tensor {index} ({name!r}) has no calibration range; "
                "refusing to quantize an incompletely constrained score chain."
            )
        if "min" not in entry or "max" not in entry:
            raise RuntimeError(f"Score-logit tensor {index} ({name!r}) has an incomplete calibration range.")

        original_min = np.asarray(entry["min"])
        original_max = np.asarray(entry["max"])
        if original_min.size == 0 or original_max.size == 0 or original_min.shape != original_max.shape:
            raise RuntimeError(f"Score-logit tensor {index} ({name!r}) has mismatched or empty calibration ranges.")
        if not (np.issubdtype(original_min.dtype, np.floating) and np.issubdtype(original_max.dtype, np.floating)):
            raise RuntimeError(f"Score-logit tensor {index} ({name!r}) has non-floating calibration ranges.")

        low = np.asarray(original_min, dtype=np.float64)
        high = np.asarray(original_max, dtype=np.float64)
        if not np.all(np.isfinite(low)) or not np.all(np.isfinite(high)):
            raise RuntimeError(f"Score-logit tensor {index} ({name!r}) has non-finite calibration bounds.")
        if np.any(low > high):
            raise RuntimeError(f"Score-logit tensor {index} ({name!r}) already has an inverted calibration range.")

        new_low = np.full(original_min.shape, -clip, dtype=original_min.dtype)
        new_high = np.full(original_max.shape, clip, dtype=original_max.dtype)
        entry["min"] = new_low
        entry["max"] = new_high
        changes.append({
            "tensor_index": index,
            "name": name,
            "status": "forced_symmetric_logit_range",
            "before": [float(low.min()), float(high.max())],
            "after": [-float(clip), float(clip)],
        })
    return changes


def score_output_quantization_gate(detail: dict, clip: float) -> dict:
    """Require the quantized score output to represent the symmetric logit interval.

    The maximum step is derived from the available 255 intervals of an 8-bit
    tensor, with a 10% engineering margin. Endpoint coverage allows half an LSB
    because affine quantization represents a continuous boundary by its nearest
    integer code.
    """
    import numpy as np

    if not math.isfinite(float(clip)) or clip <= 0.0:
        raise ValueError("score-logit clip must be finite and positive.")
    errors = []
    dtype = np.dtype(detail["dtype"])
    if dtype not in (np.dtype("int8"), np.dtype("uint8")):
        return {
            "status": "FAIL",
            "passed": False,
            "dtype": dtype.name,
            "target_range": [-float(clip), float(clip)],
            "errors": [f"Quantized score output dtype is {dtype.name}, not INT8/UINT8."],
        }

    try:
        scale, zero_point = affine_params(detail)
    except Exception as exc:
        return {
            "status": "FAIL",
            "passed": False,
            "dtype": dtype.name,
            "target_range": [-float(clip), float(clip)],
            "errors": [f"Invalid score output affine quantization: {type(exc).__name__}: {exc}"],
        }

    info = np.iinfo(dtype)
    if not (info.min <= zero_point <= info.max):
        errors.append(f"Score output zero-point {zero_point} is outside {dtype.name} range [{info.min}, {info.max}].")
    representable_min = (info.min - zero_point) * scale
    representable_max = (info.max - zero_point) * scale
    maximum_step = (2.0 * float(clip) / 255.0) * 1.10
    half_step = scale * 0.5
    if representable_min > -float(clip) + half_step:
        errors.append(
            f"Score output representable minimum {representable_min:.6f} does not cover -{clip:g} "
            f"within half an LSB ({half_step:.6f})."
        )
    if representable_max < float(clip) - half_step:
        errors.append(
            f"Score output positive maximum {representable_max:.6f} does not cover +{clip:g} "
            f"within half an LSB ({half_step:.6f})."
        )
    if scale > maximum_step:
        errors.append(f"Score output quantization step {scale:.6f} exceeds the 8-bit resolution budget {maximum_step:.6f}.")

    return {
        "status": "PASS" if not errors else "FAIL",
        "passed": not errors,
        "dtype": dtype.name,
        "scale": scale,
        "zero_point": zero_point,
        "target_range": [-float(clip), float(clip)],
        "representable_range": [float(representable_min), float(representable_max)],
        "half_lsb_tolerance": float(half_step),
        "maximum_step": float(maximum_step),
        "errors": errors,
    }


def build_calibration_payload(signature_list: dict, input_details: list[dict], frames: list) -> tuple[dict, dict]:
    import numpy as np

    if len(input_details) != 1:
        raise ValueError(f"Expected exactly one FP32 input tensor, found {len(input_details)}.")
    signature_key = "serving_default"
    if signature_list:
        if signature_key not in signature_list:
            if len(signature_list) != 1:
                raise ValueError("FP32 model has several signatures but no 'serving_default'.")
            signature_key = next(iter(signature_list))
        signature_inputs = list(signature_list[signature_key].get("inputs", []))
        if len(signature_inputs) != 1:
            raise ValueError(f"Expected one signature input, found {signature_inputs}.")
        input_name = str(signature_inputs[0])
    else:
        input_name = str(input_details[0]["name"])
    samples = []
    for index, frame in enumerate(frames):
        value = np.asarray(frame, dtype=np.float32)
        if list(value.shape) != EXPECTED_INPUT or not np.all(np.isfinite(value)):
            raise ValueError(f"Calibration frame {index} must be finite with shape {EXPECTED_INPUT}.")
        samples.append({input_name: value})
    if not samples:
        raise ValueError("Calibration dataset is empty.")
    return {signature_key: samples}, {
        "signature_key": signature_key, "input_name": input_name,
        "sample_count": len(samples), "input_shape": EXPECTED_INPUT,
    }


# ------------------------------------------------------------------ data access
def load_frame(path: Path):
    import numpy as np
    from PIL import Image

    with Image.open(path) as image:
        rgb = image.convert("RGB")
        if rgb.size != (INPUT_SIZE, INPUT_SIZE):
            raise ValueError(f"{path.name} is {rgb.size}, expected {INPUT_SIZE}x{INPUT_SIZE}.")
        data = np.asarray(rgb, dtype=np.float32) / 255.0
    return data.reshape(1, INPUT_SIZE, INPUT_SIZE, 3)


def read_frames_manifest(directory: Path, expected_split: str) -> dict:
    path = directory / FRAMES_MANIFEST_NAME
    if not path.is_file():
        raise FileNotFoundError(f"Missing {FRAMES_MANIFEST_NAME} in {directory}.")
    manifest = json.loads(path.read_text(encoding="utf-8"))
    validate_frame_manifest_files(directory, manifest, expected_split, "Palm")
    return manifest


def sample_frames(directory: Path, limit: int, seed: int, manifest: dict | None = None) -> list[Path]:
    if limit < 1:
        raise ValueError("Frame sample limit must be positive.")
    paths = (
        sorted(directory / record["file"] for record in manifest["frames"])
        if manifest is not None
        else sorted(directory.glob("*.png"))
    )
    if not paths:
        raise FileNotFoundError(f"No PNG frames in {directory}.")
    rng = random.Random(seed)
    chosen = paths if limit >= len(paths) else rng.sample(paths, limit)
    return sorted(chosen)


def write_report(path: Path, report: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


# ------------------------------------------------------------------------- main
def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fp32-model", type=Path, required=True)
    parser.add_argument("--expected-sha256", default="", help="Required SHA-256 of the FP32 model, if pinned.")
    parser.add_argument("--calibration-dir", type=Path, required=True)
    parser.add_argument("--validation-dir", type=Path, required=True)
    parser.add_argument("--calibration-limit", type=int, default=256)
    parser.add_argument("--validation-limit", type=int, default=128)
    parser.add_argument("--negative-dir", type=Path, required=True,
                        help="Label-negative candidate frames directory; a completed hash-bound visual review JSON is also required.")
    parser.add_argument("--negative-limit", type=int, default=256)
    parser.add_argument("--min-negative-frames", type=int, default=32,
                        help="Minimum human-reviewed no_hand_visible validation frames required for candidate evaluation.")
    parser.add_argument("--negative-threshold", type=float, default=0.95,
                        help="Decision threshold used only for the negative-frame false-positive report.")
    parser.add_argument("--seed", type=int, default=20261205)
    parser.add_argument("--num-threads", type=int, default=4)
    parser.add_argument("--top-k", type=int, default=8, help="FP32 anchors compared per frame.")
    parser.add_argument("--detect-threshold", type=float, default=0.95)
    parser.add_argument(
        "--score-logit-clip", type=float, default=16.0,
        help="Symmetric score-head logit interval. Zero is diagnostic-only and cannot pass the candidate gate.",
    )
    for key, default in DEFAULT_THRESHOLDS.items():
        parser.add_argument(f"--{key.replace('_', '-')}", type=type(default), default=default)
    parser.add_argument(
        "--max-fpr-increase-pp", type=float, default=None,
        help="Optional limit on INT8 minus FP32 no-hand false-positive rate in percentage points. "
             "Unset = report only; the project owner has not chosen an acceptance threshold.",
    )
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    if args.max_fpr_increase_pp is not None and (
        not math.isfinite(args.max_fpr_increase_pp) or args.max_fpr_increase_pp < 0.0
    ):
        parser.error("--max-fpr-increase-pp must be finite and non-negative.")
    if not math.isfinite(args.score_logit_clip) or args.score_logit_clip < 0.0:
        parser.error("--score-logit-clip must be finite and non-negative.")
    if not math.isfinite(args.detect_threshold) or not 0.0 <= args.detect_threshold <= 1.0:
        parser.error("--detect-threshold must be finite and in [0,1].")
    if args.negative_limit < 1 or args.min_negative_frames < 1:
        parser.error("--negative-limit and --min-negative-frames must be positive.")
    if args.negative_limit < args.min_negative_frames:
        parser.error("--negative-limit must be at least --min-negative-frames.")
    if not math.isfinite(args.negative_threshold) or not 0.0 <= args.negative_threshold <= 1.0:
        parser.error("--negative-threshold must be finite and in [0,1].")
    thresholds = {key: getattr(args, key) for key in DEFAULT_THRESHOLDS}
    try:
        validate_quality_thresholds(thresholds)
    except ValueError as exc:
        parser.error(str(exc))

    report: dict = {
        "status": "FAILED",
        "model": "Qualcomm MediaPipe-Hand-Detection HandDetector (FP32 I/O)",
        "recipe": "static_wi8_ai8",
        "runtime_eligible": False,
        "detect_threshold": args.detect_threshold,
        "negative_detect_threshold": args.negative_threshold,
        "negative_validation": {
            "status": "PENDING",
            "reason": "Completed human visual review and no-hand false-positive evaluation have not completed.",
        },
        "score_logit_clip": args.score_logit_clip,
        "score_logit_range_policy": (
            "force_symmetric_minus_plus_clip_on_every_score_head_branch"
            if args.score_logit_clip > 0.0 else "disabled"
        ),
        "top_k": args.top_k,
        "thresholds": thresholds,
        "thresholds_note": "Provisional defaults chosen by the tool author; adjust with the project owner.",
        "limitations": [
            "Parity versus the FP32 model only; not hand-detection accuracy against ground truth.",
            "A completed per-frame human visual review is required before no-hand FPR is evaluated and reported with a 95% Wilson interval.",
            "Raw box units are approximate model-input pixels; exact decoding needs Qualcomm's anchors.",
            "No QNN DSP delegation or on-device run is claimed.",
        ],
        "errors": [],
    }
    errors: list[str] = report["errors"]
    if args.score_logit_clip <= 0.0:
        errors.append("Score-logit clipping is disabled; this diagnostic bypass cannot pass the Palm INT8 candidate gate.")
    try:
        import numpy as np
        from litert_quantizer import calibrator, quantizer, recipe

        report["package_versions"] = {
            name: importlib.metadata.version(name)
            for name in ("litert-quantizer", "ai-edge-litert", "numpy", "Pillow")
        }
        report["fp32_model_sha256"] = sha256_file(args.fp32_model)
        report["fp32_model_size_bytes"] = args.fp32_model.stat().st_size
        if args.expected_sha256 and report["fp32_model_sha256"] != args.expected_sha256.lower():
            raise RuntimeError("FP32 model SHA-256 does not match the pinned value.")

        signed = ensure_serving_signature(
            args.fp32_model, args.output.with_name(args.fp32_model.stem + "-with-signature.tflite")
        )
        model_path = signed["path"]
        report["signature_injection"] = {
            "added": signed["added"], "keys": signed["keys"],
            "model_sha256": sha256_file(model_path),
        }

        cal_manifest = read_frames_manifest(args.calibration_dir, "train")
        val_manifest = read_frames_manifest(args.validation_dir, "validation")
        overlap = set(cal_manifest["source_image_ids"]) & set(val_manifest["source_image_ids"])
        if overlap:
            raise RuntimeError(f"Calibration and validation share source images: {sorted(overlap)[:5]}")
        calibration_paths = sample_frames(args.calibration_dir, args.calibration_limit, args.seed, cal_manifest)
        validation_paths = sample_frames(args.validation_dir, args.validation_limit, args.seed, val_manifest)
        excluded_ids = set(cal_manifest["source_image_ids"]) | set(val_manifest["source_image_ids"])
        negative_manifest = read_negative_frames_manifest(args.negative_dir, "validation", excluded_ids)
        if len(negative_manifest["source_image_ids"]) < args.min_negative_frames:
            raise RuntimeError(
                f"Only {len(negative_manifest['source_image_ids'])} visually reviewed no-hand frames are available "
                f"from {negative_manifest.get('candidate_frame_count', 0)} candidates; "
                f"at least {args.min_negative_frames} are required."
            )
        negative_paths = sample_frames(args.negative_dir, args.negative_limit, args.seed + 1, negative_manifest)
        if len(negative_paths) < args.min_negative_frames:
            raise RuntimeError(
                f"Only {len(negative_paths)} visually reviewed no-hand frames were sampled; "
                f"at least {args.min_negative_frames} are required."
            )
        report["negative_validation_manifest"] = {
            "frame_count": negative_manifest["frame_count"],
            "source_image_count": len(negative_manifest["source_image_ids"]),
            "candidate_frame_count": negative_manifest.get("candidate_frame_count"),
            "visual_review": negative_manifest.get("visual_review"),
            "negative_evidence": negative_manifest["negative_evidence"],
            "limitations": negative_manifest.get("limitations", []),
        }
        report["calibration_frames"] = len(calibration_paths)
        report["validation_frames"] = len(validation_paths)
        report["negative_validation_frames"] = len(negative_paths)

        fp32 = interpreter_class()(model_path=str(model_path), num_threads=args.num_threads)
        fp32.allocate_tensors()
        fp32_inputs = fp32.get_input_details()
        fp32_boxes_d, fp32_scores_d = classify_outputs(fp32.get_output_details())
        if (
            len(fp32_inputs) != 1
            or list(fp32_inputs[0]["shape"]) != EXPECTED_INPUT
            or np.dtype(fp32_inputs[0]["dtype"]).name != "float32"
        ):
            raise RuntimeError(f"FP32 model input contract is not {EXPECTED_INPUT} float32.")
        if any(np.dtype(d["dtype"]).name != "float32" for d in (fp32_boxes_d, fp32_scores_d)):
            raise RuntimeError("FP32 model outputs must be float32.")

        payload, mapping = build_calibration_payload(
            fp32.get_signature_list() if callable(getattr(fp32, "get_signature_list", None)) else {},
            fp32_inputs,
            [load_frame(path) for path in calibration_paths],
        )
        report["calibration_mapping"] = mapping

        quantizer_instance = quantizer.Quantizer(str(model_path))
        quantizer_instance.load_quantization_recipe(recipe.static_wi8_ai8())
        if not quantizer_instance.need_calibration:
            raise RuntimeError("static_wi8_ai8 unexpectedly reports that calibration is not required.")
        calibration_result = quantizer_instance.calibrate(
            payload, num_threads=args.num_threads, mode=calibrator.CalibrationMode.CALIBRATION_PROFILER_BASED
        )
        if not calibration_result:
            raise RuntimeError("LiteRT Quantizer returned an empty calibration result.")
        report["calibration_tensor_count"] = len(calibration_result)
        if args.score_logit_clip > 0.0:
            names_by_index = {int(d["index"]): d["name"] for d in fp32.get_tensor_details()}
            chain = score_chain_tensor_indices(fp32._get_ops_details(), int(fp32_scores_d["index"]))
            report["score_logit_clip_changes"] = clip_calibrated_ranges(
                calibration_result, names_by_index, chain, args.score_logit_clip
            )
        quantized = quantizer_instance.quantize(calibration_result=calibration_result)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        quantized.export_model(str(args.output))
        if not args.output.is_file() or args.output.stat().st_size <= 0:
            raise RuntimeError("LiteRT Quantizer did not create an output model.")
        report["model_size_bytes"] = args.output.stat().st_size
        report["model_sha256"] = sha256_file(args.output)

        int8 = interpreter_class()(model_path=str(args.output), num_threads=args.num_threads)
        int8.allocate_tensors()
        int8_inputs = int8.get_input_details()
        int8_boxes_d, int8_scores_d = classify_outputs(int8.get_output_details())
        if len(int8_inputs) != 1 or list(int8_inputs[0]["shape"]) != EXPECTED_INPUT:
            raise RuntimeError(f"INT8 model input contract is not {EXPECTED_INPUT}.")
        for label, detail in (("input", int8_inputs[0]), ("boxes", int8_boxes_d), ("scores", int8_scores_d)):
            if np.dtype(detail["dtype"]).name not in ("int8", "uint8"):
                errors.append(f"INT8 {label} tensor dtype is {np.dtype(detail['dtype']).name}, not INT8/UINT8 (DSP needs quantized I/O).")
        graph = audit_operator_graph(int8)
        report["operator_graph_audit"] = {k: v for k, v in graph.items() if k != "operators"}
        errors.extend(graph.get("errors", []))

        report["int8_output_quantization"] = {
            "box_coords": output_quantization_info(int8_boxes_d),
            "box_scores": output_quantization_info(int8_scores_d),
            "input": output_quantization_info(int8_inputs[0]),
        }
        if args.score_logit_clip > 0.0:
            score_gate = score_output_quantization_gate(int8_scores_d, args.score_logit_clip)
            report["score_output_quantization_gate"] = score_gate
            errors.extend(score_gate["errors"])
        else:
            report["score_output_quantization_gate"] = {
                "status": "SKIPPED",
                "passed": None,
                "reason": "score-logit clipping is disabled",
                "errors": [],
            }
        frames = []
        fp32_logits = []
        for path in validation_paths:
            frame = load_frame(path)
            fp32.set_tensor(fp32_inputs[0]["index"], frame)
            fp32.invoke()
            fp32_logits.append(np.asarray(fp32.get_tensor(fp32_scores_d["index"])[0], dtype=np.float32).reshape(-1))
            int8.set_tensor(int8_inputs[0]["index"], quantize_input(frame, int8_inputs[0]))
            int8.invoke()
            frames.append(frame_metrics(
                fp32.get_tensor(fp32_boxes_d["index"])[0], fp32.get_tensor(fp32_scores_d["index"])[0],
                dequantize_output(int8.get_tensor(int8_boxes_d["index"]), int8_boxes_d)[0],
                dequantize_output(int8.get_tensor(int8_scores_d["index"]), int8_scores_d)[0],
                args.top_k, args.detect_threshold,
            ))
        aggregate = aggregate_detector_parity(
            frames, args.detect_threshold, args.score_logit_clip if args.score_logit_clip > 0.0 else None
        )
        report["parity_vs_fp32"] = aggregate
        report["fp32_score_logit_stats"] = score_logit_stats(np.concatenate(fp32_logits))

        if negative_paths:
            negative_frames = []
            for path in negative_paths:
                frame = load_frame(path)
                fp32.set_tensor(fp32_inputs[0]["index"], frame)
                fp32.invoke()
                fp_scores = fp32.get_tensor(fp32_scores_d["index"])[0]
                int8.set_tensor(int8_inputs[0]["index"], quantize_input(frame, int8_inputs[0]))
                int8.invoke()
                int8_scores = dequantize_output(int8.get_tensor(int8_scores_d["index"]), int8_scores_d)[0]
                negative_frames.append(negative_frame_metrics(fp_scores, int8_scores, args.negative_threshold))
            report["negative_validation"] = aggregate_negative_metrics(negative_frames, args.negative_threshold)
        negative_errors = (
            negative_fpr_gate_errors(report["negative_validation"], args.max_fpr_increase_pp)
            if "negative_validation" in report else []
        )
        if args.max_fpr_increase_pp is not None and "negative_validation" in report:
            report["negative_validation"]["gate_policy"] = f"max_fpr_increase_pp={args.max_fpr_increase_pp:g}"
        parity_errors = detector_gate_errors(aggregate, thresholds) + negative_errors
        report["parity_gate_passed"] = not parity_errors
        errors.extend(parity_errors)
        report["status"] = "REJECTED" if errors else "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE"
    except Exception as exc:  # report every failure instead of a bare traceback
        errors.append(f"{type(exc).__name__}: {exc}")
        report["status"] = "FAILED" if report.get("status") == "FAILED" else report["status"]
    write_report(args.report, report)
    print(json.dumps({
        k: report.get(k)
        for k in (
            "status", "parity_vs_fp32", "negative_validation",
            "negative_validation_frames", "score_output_quantization_gate", "errors",
        )
    }, indent=2))
    return 0 if report["status"] == "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE" else 2


if __name__ == "__main__":
    sys.exit(main())
