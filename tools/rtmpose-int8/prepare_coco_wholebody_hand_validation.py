#!/usr/bin/env python3
"""Prepare COCO-WholeBody hand crops and 21-point labels for local research evaluation.

This dataset's annotation terms are research/non-commercial only. Image files
have separate per-image terms. No data is downloaded by this script.
"""
from __future__ import annotations

import argparse
import json
import math
import random
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from PIL import Image

from prepare_openimages_hand_rois import (
    DEFAULT_CONTEXT_SCALE,
    IMAGE_SIZE,
    make_runtime_square_hand_crop,
    sha256_file,
)

UPSTREAM_URL = "https://github.com/jin-s13/COCO-WholeBody"
TERMS_URL = "https://github.com/jin-s13/COCO-WholeBody#terms-of-use"
MANIFEST_NAME = "landmark_ground_truth_manifest.json"
HAND_KEYPOINT_FIELDS = {
    "left": ("lefthand_valid", "lefthand_box", "lefthand_kpts"),
    "right": ("righthand_valid", "righthand_box", "righthand_kpts"),
}


def is_http_url(value: Any) -> bool:
    if not isinstance(value, str) or not value.strip():
        return False
    parsed = urlparse(value.strip())
    return parsed.scheme in {"http", "https"} and bool(parsed.netloc)


def finite_number(value: Any, label: str) -> float:
    if isinstance(value, bool):
        raise ValueError(f"{label} must be a finite number.")
    try:
        number = float(value)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"{label} must be a finite number.") from exc
    if not math.isfinite(number):
        raise ValueError(f"{label} must be finite.")
    return number


def load_coco_document(path: Path) -> dict:
    document = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(document, dict):
        raise ValueError("COCO-WholeBody annotation root must be a JSON object.")
    for field in ("images", "annotations", "licenses"):
        if not isinstance(document.get(field), list):
            raise ValueError(f"COCO-WholeBody annotation file must contain a {field} array.")
    return document


def build_candidates(document: dict, hand_side: str = "both") -> tuple[list[dict], dict]:
    if hand_side not in {"both", "left", "right"}:
        raise ValueError("hand_side must be both, left, or right.")
    licenses: dict[str, dict] = {}
    for item in document["licenses"]:
        if isinstance(item, dict) and "id" in item:
            licenses[str(item["id"])] = item

    images: dict[str, dict] = {}
    for item in document["images"]:
        if isinstance(item, dict) and "id" in item:
            images[str(item["id"])] = item

    selected_sides = ("left", "right") if hand_side == "both" else (hand_side,)
    candidates: list[dict] = []
    skipped = Counter()

    for annotation in document["annotations"]:
        if not isinstance(annotation, dict):
            skipped["malformed_annotation"] += 1
            continue
        image_id = str(annotation.get("image_id", ""))
        image = images.get(image_id)
        if image is None:
            skipped["missing_image_record"] += 1
            continue
        for side in selected_sides:
            valid_field, box_field, points_field = HAND_KEYPOINT_FIELDS[side]
            valid_value = annotation.get(valid_field)
            # The upstream COCO-WholeBody schema declares *_valid as bool.
            # Do not coerce numeric/string lookalikes into valid annotations.
            if not isinstance(valid_value, bool) or not valid_value:
                skipped[f"{side}_invalid_or_unlabelled"] += 1
                continue
            box = annotation.get(box_field)
            points = annotation.get(points_field)
            if not isinstance(box, list) or len(box) != 4:
                skipped[f"{side}_bad_box"] += 1
                continue
            if not isinstance(points, list) or len(points) != 63:
                skipped[f"{side}_bad_keypoints"] += 1
                continue
            try:
                x, y, width, height = [
                    finite_number(value, f"{side} bbox value") for value in box
                ]
                raw_width, raw_height = image["width"], image["height"]
                if (
                    isinstance(raw_width, bool) or not isinstance(raw_width, int)
                    or isinstance(raw_height, bool) or not isinstance(raw_height, int)
                ):
                    raise ValueError("image dimensions must be JSON integers")
                image_width, image_height = raw_width, raw_height
            except (KeyError, TypeError, ValueError):
                skipped[f"{side}_bad_image_or_box_metadata"] += 1
                continue
            if image_width < 1 or image_height < 1 or width < 8 or height < 8:
                skipped[f"{side}_small_box_or_image"] += 1
                continue
            if x + width <= 0 or y + height <= 0 or x >= image_width or y >= image_height:
                skipped[f"{side}_box_outside_image"] += 1
                continue

            license_id = image.get("license")
            license_record = licenses.get(str(license_id))
            license_url = license_record.get("url") if isinstance(license_record, dict) else None
            license_name = license_record.get("name") if isinstance(license_record, dict) else None
            source_image_url = image.get("flickr_url") or image.get("coco_url")
            if not is_http_url(license_url) or not isinstance(license_name, str) or not license_name.strip():
                skipped[f"{side}_missing_image_license_metadata"] += 1
                continue
            if not is_http_url(source_image_url):
                skipped[f"{side}_missing_source_image_url"] += 1
                continue
            filename = image.get("file_name")
            if not isinstance(filename, str) or not filename.strip():
                skipped[f"{side}_missing_file_name"] += 1
                continue
            relative_path = Path(filename)
            if relative_path.is_absolute() or ".." in relative_path.parts:
                skipped[f"{side}_unsafe_source_path"] += 1
                continue

            annotation_id = str(annotation.get("id", ""))
            if not annotation_id:
                skipped[f"{side}_missing_annotation_id"] += 1
                continue
            candidates.append({
                "source_image_id": image_id,
                "source_annotation_id": annotation_id,
                "source_file_name": relative_path.as_posix(),
                "source_image_url": source_image_url,
                "image_license_id": str(license_id),
                "image_license_name": license_name.strip(),
                "image_license_url": license_url.strip(),
                "hand_side": side,
                "image_width": image_width,
                "image_height": image_height,
                "bbox_xywh": [x, y, width, height],
                "raw_keypoints": points,
            })

    candidates.sort(key=lambda item: (
        item["source_image_id"], item["source_annotation_id"], item["hand_side"]
    ))
    return candidates, {
        "candidate_count": len(candidates),
        "skipped_counts": dict(sorted(skipped.items())),
    }


def choose_candidates(candidates: list[dict], maximum: int, seed: int) -> list[dict]:
    if maximum < 1:
        raise ValueError("maximum must be positive.")
    if len(candidates) <= maximum:
        return candidates
    rng = random.Random(seed)
    selected_indices = set(rng.sample(range(len(candidates)), maximum))
    return [candidate for index, candidate in enumerate(candidates) if index in selected_indices]


def crop_geometry(
    image_width: int,
    image_height: int,
    box_xyxy_normalized: list[float],
    context_scale: float,
    minimum_crop_px: int = 64,
) -> tuple[int, int, int]:
    """Mirror Android HandRoiCrop.createCrop geometry exactly."""
    if image_width <= 0 or image_height <= 0 or minimum_crop_px < 1:
        raise ValueError("Image dimensions and minimum crop size must be positive.")
    if not 1.0 <= context_scale <= 3.0:
        raise ValueError("context_scale must be in [1.0,3.0].")
    x_min, y_min, x_max, y_max = box_xyxy_normalized
    left_px, right_px = x_min * image_width, x_max * image_width
    top_px, bottom_px = y_min * image_height, y_max * image_height
    box_width, box_height = right_px - left_px, bottom_px - top_px
    if min(box_width, box_height) < 8.0:
        raise ValueError("Hand box is too small to form a reliable ROI.")
    requested = math.ceil(max(box_width, box_height) * context_scale)
    side = min(max(requested, minimum_crop_px), min(image_width, image_height))
    center_x = (left_px + right_px) * 0.5
    center_y = (top_px + bottom_px) * 0.5
    # Kotlin Float.roundToInt(): nearest integer, ties toward +infinity.
    crop_left = min(max(math.floor(center_x - side * 0.5 + 0.5), 0), image_width - side)
    crop_top = min(max(math.floor(center_y - side * 0.5 + 0.5), 0), image_height - side)
    return crop_left, crop_top, side


def transform_keypoints(
    raw: list,
    crop_left: int,
    crop_top: int,
    crop_side: int,
    min_visible: int,
) -> list[list[float | int]]:
    if len(raw) != 63:
        raise ValueError("COCO-WholeBody hand annotations must contain exactly 21 [x,y,v] points.")
    transformed: list[list[float | int]] = []
    visible_count = 0
    scale = IMAGE_SIZE / float(crop_side)
    for index in range(21):
        x = finite_number(raw[index * 3], f"keypoint {index} x")
        y = finite_number(raw[index * 3 + 1], f"keypoint {index} y")
        raw_visibility = raw[index * 3 + 2]
        if (
            isinstance(raw_visibility, bool)
            or not isinstance(raw_visibility, int)
            or raw_visibility not in (0, 1, 2)
        ):
            raise ValueError(
                f"keypoint {index} visibility must be the COCO integer 0, 1, or 2."
            )
        visibility = raw_visibility
        if visibility == 0:
            transformed.append([0.0, 0.0, 0])
            continue

        # PIL resize maps pixel centres with a half-pixel offset.
        crop_x = (x - crop_left + 0.5) * scale - 0.5
        crop_y = (y - crop_top + 0.5) * scale - 0.5
        if not (0.0 <= crop_x < IMAGE_SIZE and 0.0 <= crop_y < IMAGE_SIZE):
            transformed.append([0.0, 0.0, 0])
            continue
        # Preserve the upstream COCO visibility class exactly. Do not turn
        # arbitrary positive confidences into labels with invented semantics.
        transformed.append([crop_x, crop_y, visibility])
        visible_count += 1

    if visible_count < min_visible:
        raise ValueError(
            f"only {visible_count} labelled landmarks remain inside the crop; "
            f"required minimum is {min_visible}."
        )
    return transformed


def safe_image_path(images_root: Path, relative_name: str) -> Path:
    root = images_root.resolve(strict=True)
    source = (root / relative_name).resolve(strict=True)
    if not source.is_relative_to(root) or not source.is_file():
        raise ValueError(f"Image path is missing or escapes --images-dir: {relative_name}")
    return source


def prepare_coco_wholebody_hand_validation(
    annotations_path: Path,
    images_dir: Path,
    output_dir: Path,
    split: str,
    allow_research_noncommercial: bool,
    hand_side: str = "both",
    max_samples: int = 1024,
    min_samples: int = 1,
    min_visible_keypoints: int = 12,
    seed: int = 20261204,
    context_scale: float = DEFAULT_CONTEXT_SCALE,
) -> dict:
    if not allow_research_noncommercial:
        raise PermissionError(
            "COCO-WholeBody is restricted to research/non-commercial use. "
            "Pass --allow-research-noncommercial only when those terms fit your use."
        )
    if split not in {"validation", "test"}:
        raise ValueError("Ground-truth hand accuracy import only accepts validation or test split.")
    if min_samples < 1 or min_visible_keypoints < 1 or min_visible_keypoints > 21:
        raise ValueError("min_samples and min_visible_keypoints are out of range.")
    if not 1.0 <= context_scale <= 3.0:
        raise ValueError("context_scale must be in [1.0,3.0].")
    if not annotations_path.is_file():
        raise FileNotFoundError(annotations_path)
    if not images_dir.is_dir():
        raise NotADirectoryError(images_dir)
    if output_dir.exists() and any(output_dir.iterdir()):
        raise FileExistsError(f"Refusing to overwrite non-empty output directory: {output_dir}")

    document = load_coco_document(annotations_path)
    candidates, candidate_summary = build_candidates(document, hand_side)
    selected = choose_candidates(candidates, max_samples, seed)
    output_dir.mkdir(parents=True, exist_ok=True)

    manifest = {
        "schema_version": 1,
        "status": "FAILED",
        "split": split,
        "coordinate_space": "crop_256_pixels",
        "keypoint_names": [
            "wrist",
            "thumb1", "thumb2", "thumb3", "thumb4",
            "forefinger1", "forefinger2", "forefinger3", "forefinger4",
            "middle_finger1", "middle_finger2", "middle_finger3", "middle_finger4",
            "ring_finger1", "ring_finger2", "ring_finger3", "ring_finger4",
            "pinky_finger1", "pinky_finger2", "pinky_finger3", "pinky_finger4",
        ],
        "dataset": {
            "name": "COCO-WholeBody V1.0 hand subset",
            "source_dataset": "COCO-WholeBody",
            "license": (
                "Research/non-commercial use only for COCO-WholeBody annotations; "
                "image files retain their separate source-image licenses."
            ),
            "source_url": UPSTREAM_URL,
            "terms_url": TERMS_URL,
            "attribution": (
                "COCO-WholeBody (Jin et al., ECCV 2020); source image attribution and "
                "license are recorded per sample."
            ),
        },
        "annotation_scope": "per-hand 21-point 2D landmark annotations and hand bounding boxes",
        "annotation_license_notice": (
            "The upstream COCO-WholeBody repository states research/non-commercial use only "
            "for this dataset and identifies its annotations as CC BY 4.0. Commercial use "
            "requires permission from the upstream rights holder."
        ),
        "image_license_notice": (
            "The upstream repository does not own the source images. Every sample below records "
            "the COCO/Flickr image license metadata supplied in the annotation file; this importer "
            "does not grant new image rights."
        ),
        "hand_side_filter": hand_side,
        "context_scale": context_scale,
        "output_size": [IMAGE_SIZE, IMAGE_SIZE],
        "min_visible_keypoints": min_visible_keypoints,
        "seed": seed,
        "selected_count": len(selected),
        "saved_count": 0,
        "candidate_summary": candidate_summary,
        "rejected_counts": Counter(),
        "crop_errors": [],
        "samples": [],
        "runtime_eligible": False,
    }

    for candidate in selected:
        try:
            source_path = safe_image_path(images_dir, candidate["source_file_name"])
            with Image.open(source_path) as source:
                exif_orientation = source.getexif().get(274, 1)
                if exif_orientation not in (None, 1):
                    raise ValueError(
                        f"EXIF orientation {exif_orientation} is unsupported because it changes label coordinates."
                    )
                if source.size != (candidate["image_width"], candidate["image_height"]):
                    raise ValueError(
                        f"image dimensions {source.size} do not match annotation metadata "
                        f"{(candidate['image_width'], candidate['image_height'])}."
                    )
                x, y, width, height = candidate["bbox_xywh"]
                normalized_box = [
                    x / candidate["image_width"],
                    y / candidate["image_height"],
                    (x + width) / candidate["image_width"],
                    (y + height) / candidate["image_height"],
                ]
                crop, (crop_left, crop_top, crop_side) = make_runtime_square_hand_crop(
                    source, normalized_box, context_scale=context_scale,
                    minimum_crop_px=64, output_size=IMAGE_SIZE
                )
            keypoints = transform_keypoints(
                candidate["raw_keypoints"],
                crop_left,
                crop_top,
                crop_side,
                min_visible_keypoints,
            )
            safe_id = re.sub(r"[^A-Za-z0-9_-]", "_", candidate["source_image_id"])
            safe_ann = re.sub(r"[^A-Za-z0-9_-]", "_", candidate["source_annotation_id"])
            filename = f"coco_{safe_id}_{safe_ann}_{candidate['hand_side']}.png"
            destination = output_dir / filename
            crop.save(destination, format="PNG", optimize=True)
            manifest["samples"].append({
                "image": filename,
                "image_sha256": sha256_file(destination),
                "keypoints": keypoints,
                "source_image_id": candidate["source_image_id"],
                "source_annotation_id": candidate["source_annotation_id"],
                "source_image_url": candidate["source_image_url"],
                "source_file_name": candidate["source_file_name"],
                "image_license_id": candidate["image_license_id"],
                "image_license_name": candidate["image_license_name"],
                "image_license_url": candidate["image_license_url"],
                "hand_side": candidate["hand_side"],
            })
        except Exception as exc:
            manifest["crop_errors"].append({
                "source_image_id": candidate["source_image_id"],
                "source_annotation_id": candidate["source_annotation_id"],
                "hand_side": candidate["hand_side"],
                "error": f"{type(exc).__name__}: {exc}",
            })

    manifest["saved_count"] = len(manifest["samples"])
    manifest["rejected_counts"] = dict(sorted(Counter(
        item["error"].split(":", 1)[0] for item in manifest["crop_errors"]
    ).items()))
    manifest["status"] = "PASS" if manifest["saved_count"] >= min_samples else "FAILED"
    manifest_path = output_dir / MANIFEST_NAME
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    if manifest["status"] != "PASS":
        raise RuntimeError(
            f"Prepared {manifest['saved_count']} labelled crops; minimum is {min_samples}. "
            f"Inspect {manifest_path}."
        )
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--annotations", type=Path, required=True)
    parser.add_argument("--images-dir", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--split", choices=("validation", "test"), required=True)
    parser.add_argument("--hand-side", choices=("both", "left", "right"), default="both")
    parser.add_argument("--max-samples", type=int, default=1024)
    parser.add_argument("--min-samples", type=int, default=1)
    parser.add_argument("--min-visible-keypoints", type=int, default=12)
    parser.add_argument("--seed", type=int, default=20261204)
    parser.add_argument("--context-scale", type=float, default=DEFAULT_CONTEXT_SCALE)
    parser.add_argument(
        "--allow-research-noncommercial",
        action="store_true",
        help="Explicitly acknowledge the upstream COCO-WholeBody research/non-commercial restriction.",
    )
    args = parser.parse_args()
    try:
        report = prepare_coco_wholebody_hand_validation(
            annotations_path=args.annotations,
            images_dir=args.images_dir,
            output_dir=args.output_dir,
            split=args.split,
            allow_research_noncommercial=args.allow_research_noncommercial,
            hand_side=args.hand_side,
            max_samples=args.max_samples,
            min_samples=args.min_samples,
            min_visible_keypoints=args.min_visible_keypoints,
            seed=args.seed,
            context_scale=args.context_scale,
        )
        print(json.dumps(report, indent=2))
        return 0
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
