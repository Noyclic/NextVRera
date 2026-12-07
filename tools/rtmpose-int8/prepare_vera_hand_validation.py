#!/usr/bin/env python3
"""Build a held-out VERA-Hand landmark test manifest from local source images.

This is TEST-only. It derives proxy ROIs from verified keypoint envelopes because
VERA-Hand does not publish detector boxes. Scores are conditional on those
keypoint-derived crops and do not measure detector recall or end-to-end tracking.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any

from PIL import Image
from prepare_openimages_hand_rois import make_runtime_square_hand_crop, sha256_file

WIDTH, HEIGHT, SIZE = 640, 480, 256
MANIFEST = "landmark_ground_truth_manifest.json"
EMPTY_FRAMES = "vera_hand_empty_frames.json"
KEYPOINT_NAMES = (
    "wrist", "thumb1", "thumb2", "thumb3", "thumb4",
    "forefinger1", "forefinger2", "forefinger3", "forefinger4",
    "middle_finger1", "middle_finger2", "middle_finger3", "middle_finger4",
    "ring_finger1", "ring_finger2", "ring_finger3", "ring_finger4",
    "pinky_finger1", "pinky_finger2", "pinky_finger3", "pinky_finger4",
)
SOURCE = "https://github.com/GibranBenitez/VERA-Hand"
PROJECT = "https://gibranbenitez.github.io/VERA_Hand/"
DRIVE = "https://drive.google.com/drive/folders/1JphSAR9u4K0ZWUHfGbAC8JIoPuw7jIKF"

def parse_frame_name(name: str) -> tuple[str, int]:
    if not isinstance(name, str) or Path(name).name != name:
        raise ValueError("Frame key must be a plain filename.")
    match = re.fullmatch(r"(.+)_(\d{6})\.jpg", name)
    if not match or int(match.group(2)) < 1:
        raise ValueError(f"Unexpected VERA-Hand frame filename: {name!r}")
    return match.group(1), int(match.group(2))

def parse_hand(hand: Any, frame_name: str) -> tuple[int, list[list[float] | None]]:
    if not isinstance(hand, dict):
        raise ValueError(f"{frame_name}: hand entry must be an object.")
    side = hand.get("is_right")
    if isinstance(side, bool) or not isinstance(side, int) or side not in (0, 1):
        raise ValueError(f"{frame_name}: is_right must be integer 0 or 1.")
    raw = hand.get("hand_pts")
    if not isinstance(raw, list) or len(raw) != 21:
        raise ValueError(f"{frame_name}: expected exactly 21 MediaPipe-order points.")
    points: list[list[float] | None] = []
    for i, point in enumerate(raw):
        if point is None:
            points.append(None)
            continue
        if not isinstance(point, (list, tuple)) or len(point) != 2:
            raise ValueError(f"{frame_name}: point {i} must be null or [x,y].")
        values = []
        for axis, value in zip(("x", "y"), point):
            if isinstance(value, bool):
                raise ValueError(f"{frame_name}: point {i} {axis} cannot be boolean.")
            try:
                number = float(value)
            except (TypeError, ValueError) as exc:
                raise ValueError(f"{frame_name}: point {i} {axis} must be numeric.") from exc
            if not math.isfinite(number):
                raise ValueError(f"{frame_name}: point {i} {axis} must be finite.")
            values.append(number)
        points.append(values)
    return int(side), points

def hand_size_from_points(points: list[list[float] | None]) -> float | None:
    """VERA's canonical scale: pixel distance between wrist (0) and middle MCP (9)."""
    wrist, middle_mcp = points[0], points[9]
    if wrist is None or middle_mcp is None:
        return None
    size = math.hypot(wrist[0] - middle_mcp[0], wrist[1] - middle_mcp[1])
    return size if math.isfinite(size) and size > 0 else None


def build_hand_size_fallbacks(parsed_frames):
    """Match VERA's per-video/hand-side mean, then global hand-side mean fallback."""
    per_video_values: dict[tuple[str, int], list[float]] = {}
    global_values: dict[int, list[float]] = {0: [], 1: []}
    for frame_name, video, _frame, hands in parsed_frames:
        for hand in hands:
            try:
                side, points = parse_hand(hand, frame_name)
            except ValueError:
                continue
            size = hand_size_from_points(points)
            if size is None:
                continue
            per_video_values.setdefault((video, side), []).append(size)
            global_values[side].append(size)
    per_video_means = {key: sum(values) / len(values) for key, values in per_video_values.items()}
    global_means = {side: sum(values) / len(values) for side, values in global_values.items() if values}
    return per_video_means, global_means


def resolve_hand_size(points, video: str, side: int, per_video_means, global_means):
    """Return canonical VERA hand scale and the exact fallback source used."""
    direct = hand_size_from_points(points)
    if direct is not None:
        return direct, "wrist_to_middle_mcp"
    local = per_video_means.get((video, side))
    if local is not None and local > 0:
        return local, "video_side_mean_fallback"
    global_value = global_means.get(side)
    if global_value is not None and global_value > 0:
        return global_value, "global_side_mean_fallback"
    return None, "unavailable"


def proxy_box(points: list[list[float] | None], minimum: int) -> tuple[list[float], int]:
    visible = [p for p in points if p is not None and 0 <= p[0] < WIDTH and 0 <= p[1] < HEIGHT]
    if len(visible) < minimum:
        raise ValueError(f"Only {len(visible)} in-frame keypoints; need {minimum}.")
    left, right = min(p[0] for p in visible), max(p[0] for p in visible)
    top, bottom = min(p[1] for p in visible), max(p[1] for p in visible)
    if right - left < 8 or bottom - top < 8:
        raise ValueError("Keypoint envelope is too small for a stable ROI.")
    return [left / WIDTH, top / HEIGHT, right / WIDTH, bottom / HEIGHT], len(visible)

def transform_points(points, left: int, top: int, side: int, minimum: int):
    scale = SIZE / float(side)
    out, labelled, dropped = [], 0, 0
    for point in points:
        if point is None or not (0 <= point[0] < WIDTH and 0 <= point[1] < HEIGHT):
            out.append([0.0, 0.0, 0]); dropped += 1
            continue
        x = (point[0] - left + 0.5) * scale - 0.5
        y = (point[1] - top + 0.5) * scale - 0.5
        if not (0 <= x < SIZE and 0 <= y < SIZE):
            out.append([0.0, 0.0, 0]); dropped += 1
            continue
        # VERA has no visibility/occlusion classes: 2 here means scored only.
        out.append([x, y, 2]); labelled += 1
    if labelled < minimum:
        raise ValueError(f"Only {labelled} points remain in crop; need {minimum}.")
    return out, labelled, dropped

def prepare(annotations: Path, images: Path, output: Path, *, expected_videos=52,
            expected_frame_count=10768, expected_hand_count=10690,
            expected_empty_frame_count=261, min_box_points=3,
            min_labelled_points=1, min_samples=1, max_samples=0,
            min_retention_rate=0.90, seed=20261207, context_scale=1.6):
    if not annotations.is_file():
        raise FileNotFoundError(annotations)
    if not images.is_dir():
        raise NotADirectoryError(images)
    if output.exists() and any(output.iterdir()):
        raise FileExistsError(f"Refusing to overwrite non-empty output: {output}")
    if expected_videos < 1 or expected_frame_count < 1 or expected_hand_count < 1:
        raise ValueError("Expected video, frame, and hand counts must be positive.")
    if expected_empty_frame_count < 0 or min_samples < 1 or max_samples < 0:
        raise ValueError("Empty-frame count must be non-negative; sample counts must be valid.")
    if not math.isfinite(min_retention_rate) or not 0.0 <= min_retention_rate <= 1.0:
        raise ValueError("min_retention_rate must be finite and in [0,1].")
    if not 2 <= min_box_points <= 21 or not 1 <= min_labelled_points <= 21:
        raise ValueError("Keypoint minimums are outside the valid range.")
    if not 1.0 <= context_scale <= 3.0:
        raise ValueError("context_scale must be in [1.0,3.0].")
    data = json.loads(annotations.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not data:
        raise ValueError("Annotation root must be a non-empty frame-name object.")

    parsed, videos, empty, histogram = [], set(), [], Counter()
    for name, hands in data.items():
        video, frame = parse_frame_name(name)
        if not isinstance(hands, list):
            raise ValueError(f"{name}: frame value must be a list of hands.")
        videos.add(video)
        histogram[len(hands)] += 1
        if not hands:
            empty.append(name)
        parsed.append((name, video, frame, hands))
    actual_hand_count = sum(len(hands) for _name, _video, _frame, hands in parsed)
    if len(videos) != expected_videos:
        raise ValueError(f"Expected {expected_videos} held-out test videos, found {len(videos)}.")
    if len(parsed) != expected_frame_count:
        raise ValueError(f"Expected {expected_frame_count} source frames, found {len(parsed)}.")
    if actual_hand_count != expected_hand_count:
        raise ValueError(f"Expected {expected_hand_count} hand annotations, found {actual_hand_count}.")
    if len(empty) != expected_empty_frame_count:
        raise ValueError(f"Expected {expected_empty_frame_count} empty frames, found {len(empty)}.")
    per_video_hand_sizes, global_hand_sizes = build_hand_size_fallbacks(parsed)

    output.mkdir(parents=True, exist_ok=True)
    samples, rejected = [], Counter()
    for name, video, frame, hands in sorted(parsed):
        source_path = (images / name).resolve(strict=True)
        if not source_path.is_relative_to(images.resolve()):
            raise ValueError(f"Unsafe image path: {name}")
        with Image.open(source_path) as source:
            if source.getexif().get(274, 1) not in (None, 1):
                raise ValueError(f"{name}: EXIF rotation conflicts with fixed source coordinates.")
            if source.size != (WIDTH, HEIGHT):
                raise ValueError(f"{name}: expected 640x480; got {source.size}.")
            source_hash = sha256_file(source_path)
            for hand_index, hand in enumerate(hands):
                try:
                    side_flag, points = parse_hand(hand, name)
                    hand_size_px, hand_size_source = resolve_hand_size(
                        points, video, side_flag, per_video_hand_sizes, global_hand_sizes
                    )
                    box, in_frame_count = proxy_box(points, min_box_points)
                    crop, (left, top, crop_side) = make_runtime_square_hand_crop(
                        source, box, context_scale=context_scale, minimum_crop_px=64, output_size=SIZE
                    )
                    transformed, labelled, dropped = transform_points(
                        points, left, top, crop_side, min_labelled_points
                    )
                except Exception as exc:
                    rejected[type(exc).__name__] += 1
                    continue
                source_name_hash = hashlib.sha256(name.encode("utf-8")).hexdigest()[:16]
                filename = f"vera_{source_name_hash}_hand{hand_index:02d}.png"
                target = output / filename
                crop.save(target, format="PNG", optimize=True)
                crop_hash = sha256_file(target)
                samples.append({
                    "image": filename, "image_sha256": crop_hash, "keypoints": transformed,
                    "source_image_id": name, "source_video_id": video, "source_frame": frame,
                    "source_frame_sha256": source_hash, "source_hand_index": hand_index,
                    "hand_side": "right" if side_flag else "left",
                    "hand_size_px": hand_size_px,
                    "hand_size_source": hand_size_source,
                    "crop_side_px": crop_side,
                    "bbox_source": "derived_from_verified_21_keypoint_envelope",
                    "bbox_xyxy_pixels": [left, top, left + crop_side, top + crop_side],
                    "in_frame_keypoint_count": in_frame_count,
                    "labelled_keypoint_count": labelled, "dropped_keypoint_count": dropped,
                })

    ordered = sorted(samples, key=lambda x: (x["source_video_id"], x["source_frame"], x["source_hand_index"]))
    source_hand_count = sum(count * frames for count, frames in histogram.items())
    retention_rate = len(ordered) / float(source_hand_count) if source_hand_count else 0.0
    duplicate_content_counts = Counter(sample["image_sha256"] for sample in ordered)
    duplicate_crop_content_count = sum(max(0, count - 1) for count in duplicate_content_counts.values())
    def cleanup_partial_output():
        if output.exists():
            for child in output.iterdir():
                if child.is_file():
                    child.unlink()
            output.rmdir()
    if retention_rate < min_retention_rate:
        cleanup_partial_output()
        raise RuntimeError(
            f"Prepared only {len(ordered)}/{source_hand_count} hand crops "
            f"({retention_rate:.1%}); minimum retention is {min_retention_rate:.1%}; "
            f"rejected={dict(rejected)}"
        )
    if max_samples and len(ordered) > max_samples:
        rng = random.Random(seed)
        chosen = set(rng.sample(range(len(ordered)), max_samples))
        selected = [s for i, s in enumerate(ordered) if i in chosen]
        kept = {s["image"] for s in selected}
        for sample in ordered:
            if sample["image"] not in kept:
                (output / sample["image"]).unlink(missing_ok=True)
    else:
        selected = ordered
    if len(selected) < min_samples:
        cleanup_partial_output()
        raise RuntimeError(f"Only {len(selected)} hand crops prepared; need {min_samples}; rejected={dict(rejected)}")

    manifest = {
        "schema_version": 1, "status": "PASS", "split": "test",
        "smoke_only": bool(max_samples and len(ordered) > max_samples),
        "allow_duplicate_image_content": True,
        "coordinate_space": "crop_256_pixels",
        "visibility_semantics": "unstratified_annotated_points",
        "keypoint_names": list(KEYPOINT_NAMES),
        "dataset": {
            "name": "VERA-Hand verified 2D hand pose benchmark", "source_dataset": "VERA-Hand",
            "license": "CC BY 4.0", "license_url": "https://creativecommons.org/licenses/by/4.0/",
            "source_url": SOURCE, "project_url": PROJECT, "data_url": DRIVE,
            "attribution": "Gibran Benitez-Garcia and Hiroki Takahashi, VERA-Hand: A Verified Multidimensional Benchmark for 2D Hand Pose Estimation in Third-Person Dynamic Gesture Videos, arXiv:2610.32517 (2026), accepted to WACV 2027; and the original IPN Hand dataset.",
        },
        "annotation_scope": "manually verified 2D MediaPipe-order landmarks with left/right label",
        "source_split": "official IPN Hand held-out test videos",
        "source_annotations": {
            "file_name": annotations.name,
            "sha256": sha256_file(annotations),
            "source_url": "https://github.com/GibranBenitez/VERA-Hand/blob/master/annotations/vera_hand_gt.json",
        },
        "source_video_ids": sorted(videos),
        "source_video_count": len(videos), "source_frame_count": len(parsed),
        "expected_frame_count": expected_frame_count,
        "source_hand_count": source_hand_count,
        "expected_hand_count": expected_hand_count,
        "expected_empty_frame_count": expected_empty_frame_count,
        "prepared_hand_count": len(ordered),
        "retention_rate": retention_rate,
        "min_retention_rate": min_retention_rate,
        "duplicate_crop_content_count": duplicate_crop_content_count,
        "empty_frame_count": len(empty),
        "frame_hand_count_histogram": {str(k): v for k, v in sorted(histogram.items())},
        "context_scale": context_scale,
        "crop_geometry": "Android-compatible bounded square crop, 64px minimum, 256x256 bilinear resize",
        "crop_label_geometry": "proxy ROI derived from in-frame verified keypoint envelope; source has no detector boxes",
        "visibility_note": "No per-keypoint occlusion labels exist. Evaluator value 2 means annotated/scored only; visibility breakdown is disabled.",
        "hand_scale_definition": "Euclidean distance between source-frame wrist landmark 0 and middle MCP landmark 9; fallback to mean for the same video and handedness, then global mean for that handedness.",
        "normalized_metrics": "Normalized MPJPE and micro PCK@0.02/0.05/0.10 are computed after mapping crop-coordinate errors back to source-frame pixels.",
        "evaluation_scope": "Landmark accuracy conditional on keypoint-derived oracle crops only; not detector recall, box accuracy, false positives, or end-to-end tracking.",
        "seed": seed, "selected_count": len(selected), "saved_count": len(selected),
        "rejected_counts": dict(sorted(rejected.items())), "runtime_eligible": False, "samples": selected,
        "limitations": [
            "Held-out TEST only: never use frames for training, calibration, or threshold tuning.",
            "Crop boxes are derived from verified landmarks, not upstream detector boxes.",
            "Scores are conditional on oracle/keypoint-derived crops; detector recall and end-to-end tracking are not measured.",
            "No per-keypoint occlusion classes are provided; visibility-stratified metrics are unavailable.",
            "Retain CC BY 4.0 attribution and license obligations for derived images.",
            "No QNN DSP, Android FPS, thermal, or runtime eligibility claim is made.",
        ],
    }
    (output / MANIFEST).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    (output / EMPTY_FRAMES).write_text(json.dumps({
        "dataset": "VERA-Hand", "split": "test", "empty_frame_count": len(empty),
        "source_frame_count": len(parsed), "empty_frame_names": sorted(empty),
        "purpose": "No-hand frames reserved for separate detector-only evaluation; not used for pose crops.",
    }, indent=2) + "\n", encoding="utf-8")
    return manifest

def main() -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--annotations", type=Path, required=True)
    p.add_argument("--images-dir", type=Path, required=True)
    p.add_argument("--output-dir", type=Path, required=True)
    p.add_argument("--expected-video-count", type=int, default=52)
    p.add_argument("--expected-frame-count", type=int, default=10768)
    p.add_argument("--expected-hand-count", type=int, default=10690)
    p.add_argument("--expected-empty-frame-count", type=int, default=261)
    p.add_argument("--min-box-points", type=int, default=3)
    p.add_argument("--min-labelled-points", type=int, default=1)
    p.add_argument("--min-samples", type=int, default=1)
    p.add_argument("--min-retention-rate", type=float, default=0.90,
                   help="Fail closed if fewer than this fraction of source hand annotations produce valid crops.")
    p.add_argument("--max-samples", type=int, default=0, help="Smoke subset; 0 prepares all frames.")
    p.add_argument("--seed", type=int, default=20261207)
    p.add_argument("--context-scale", type=float, default=1.6)
    a = p.parse_args()
    try:
        result = prepare(a.annotations, a.images_dir, a.output_dir,
                         expected_videos=a.expected_video_count,
                         expected_frame_count=a.expected_frame_count,
                         expected_hand_count=a.expected_hand_count,
                         expected_empty_frame_count=a.expected_empty_frame_count,
                         min_box_points=a.min_box_points,
                         min_labelled_points=a.min_labelled_points, min_samples=a.min_samples,
                         max_samples=a.max_samples, min_retention_rate=a.min_retention_rate,
                         seed=a.seed, context_scale=a.context_scale)
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2
    print(json.dumps({k: result[k] for k in (
        "status", "split", "source_video_count", "source_frame_count", "empty_frame_count",
        "saved_count", "smoke_only", "retention_rate", "duplicate_crop_content_count"
    )}, indent=2))
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
