#!/usr/bin/env python3
"""Prepare licensed Open Images Human-hand ROI crops for RTMPose-M calibration.

This is a data-preparation utility only. It never trains, fine-tunes, or changes
model weights. Image files are downloaded separately with the official Open
Images downloader. Every output crop has a source/license/attribution manifest.
"""
from __future__ import annotations

import argparse
import csv
import gzip
import hashlib
import json
import math
import random
import sys
from pathlib import Path
from typing import TextIO

from PIL import Image, ImageOps

MANIFEST_NAME = "openimages_hand_rois_manifest.json"
IMAGE_SIZE = 256
DEFAULT_LICENSE = "CC BY 2.0"
# MMPose v1.3.2 GetBBoxCenterScale default used by the pinned Hand5 val pipeline.
DEFAULT_CONTEXT_SCALE = 1.25


def open_csv_text(path: Path) -> TextIO:
    if path.suffix.casefold() == ".gz":
        return gzip.open(path, "rt", encoding="utf-8-sig", newline="")
    return path.open("r", encoding="utf-8-sig", newline="")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_human_hand_mid(path: Path) -> str:
    matches = set()
    with open_csv_text(path) as handle:
        reader = csv.reader(handle)
        for row in reader:
            if len(row) < 2:
                continue
            if row[0].strip().casefold() in {"labelname", "label_name"}:
                continue
            if row[1].strip().casefold() == "human hand":
                matches.add(row[0].strip())
    if len(matches) != 1:
        raise ValueError(
            "Expected exactly one Human hand class in the class-description CSV; "
            f"found {len(matches)}."
        )
    return next(iter(matches))


def is_zero_flag(value: str | None) -> bool:
    try:
        return float(str(value).strip()) == 0.0
    except (TypeError, ValueError):
        return False


def normalised_box(row: dict[str, str]) -> tuple[float, float, float, float]:
    try:
        x_min = float(row["XMin"])
        x_max = float(row["XMax"])
        y_min = float(row["YMin"])
        y_max = float(row["YMax"])
    except (KeyError, TypeError, ValueError) as exc:
        raise ValueError("Malformed Open Images hand bounding box.") from exc
    if not all(0.0 <= value <= 1.0 for value in (x_min, x_max, y_min, y_max)):
        raise ValueError("Hand box coordinates must be normalized to [0,1].")
    if x_max <= x_min or y_max <= y_min:
        raise ValueError("Hand box has zero or negative area.")
    return x_min, y_min, x_max, y_max




def canonical_license(value: str) -> str:
    """Normalize documented Open Images license URLs and human-readable aliases."""
    normalized = str(value).strip().casefold().rstrip("/")
    aliases = {
        "cc by 2.0": "cc by 2.0",
        "https://creativecommons.org/licenses/by/2.0": "cc by 2.0",
    }
    return aliases.get(normalized, normalized)

def collect_hand_candidates(
    split: str,
    boxes_csv: Path,
    class_descriptions_csv: Path,
    image_metadata_csv: Path,
    allowed_license: str = DEFAULT_LICENSE,
) -> tuple[str, list[dict], dict]:
    if split not in {"train", "validation", "test"}:
        raise ValueError("Open Images split must be train, validation, or test.")
    for path in (boxes_csv, class_descriptions_csv, image_metadata_csv):
        if not path.is_file():
            raise FileNotFoundError(path)

    hand_mid = read_human_hand_mid(class_descriptions_csv)
    candidates: dict[str, list[dict]] = {}
    rejected = {
        "wrong_class": 0, "low_confidence": 0, "nonzero_quality_flag": 0,
        "bad_box": 0, "empty_image_id": 0, "missing_metadata": 0,
        "wrong_subset": 0, "license_mismatch": 0, "rotation_not_zero": 0,
        "missing_attribution": 0,
    }

    with open_csv_text(boxes_csv) as handle:
        reader = csv.DictReader(handle)
        required = {
            "ImageID", "LabelName", "Confidence", "XMin", "XMax", "YMin", "YMax",
            "Source", "IsOccluded", "IsTruncated", "IsGroupOf", "IsDepiction",
        }
        missing = required.difference(reader.fieldnames or [])
        if missing:
            raise ValueError(f"Boxes CSV is missing columns: {sorted(missing)}")
        for row in reader:
            if row.get("LabelName", "").strip() != hand_mid:
                rejected["wrong_class"] += 1
                continue
            image_id = row.get("ImageID", "").strip()
            if not image_id:
                rejected["empty_image_id"] += 1
                continue
            try:
                confidence = float(row.get("Confidence", ""))
            except (TypeError, ValueError):
                confidence = 0.0
            if confidence < 1.0:
                rejected["low_confidence"] += 1
                continue
            if not all(is_zero_flag(row.get(name)) for name in (
                "IsOccluded", "IsTruncated", "IsGroupOf", "IsDepiction"
            )):
                rejected["nonzero_quality_flag"] += 1
                continue
            try:
                box = normalised_box(row)
            except ValueError:
                rejected["bad_box"] += 1
                continue
            if row.get("Source", "").strip() not in {"xclick", "activemil"}:
                continue
            x_min, y_min, x_max, y_max = box
            area = (x_max - x_min) * (y_max - y_min)
            candidates.setdefault(image_id, []).append({
                "box": box, "box_area": area,
                "box_source": row.get("Source", "").strip(),
            })

    candidate_ids = set(candidates)
    metadata_by_id: dict[str, dict] = {}
    with open_csv_text(image_metadata_csv) as handle:
        reader = csv.DictReader(handle)
        required = {
            "ImageID", "Subset", "OriginalURL", "OriginalLandingURL",
            "License", "Author", "Title", "Rotation",
        }
        missing = required.difference(reader.fieldnames or [])
        if missing:
            raise ValueError(f"Image metadata CSV is missing columns: {sorted(missing)}")
        for row in reader:
            image_id = row.get("ImageID", "").strip()
            if image_id in candidate_ids:
                metadata_by_id[image_id] = row

    eligible = []
    for image_id in sorted(candidate_ids):
        metadata = metadata_by_id.get(image_id)
        if metadata is None:
            rejected["missing_metadata"] += 1
            continue
        if metadata.get("Subset", "").strip().casefold() != split:
            rejected["wrong_subset"] += 1
            continue
        if canonical_license(metadata.get("License", "")) != canonical_license(allowed_license):
            rejected["license_mismatch"] += 1
            continue
        try:
            rotation = float(metadata.get("Rotation", ""))
        except (TypeError, ValueError):
            rotation = float("nan")
        if rotation != 0.0:
            rejected["rotation_not_zero"] += 1
            continue
        if not all(metadata.get(name, "").strip() for name in (
            "OriginalURL", "OriginalLandingURL", "Author", "Title"
        )):
            rejected["missing_attribution"] += 1
            continue

        best = max(
            candidates[image_id],
            key=lambda item: (item["box_area"], item["box_source"], item["box"]),
        )
        eligible.append({
            "source_image_id": image_id,
            "source_split": split,
            "label_mid": hand_mid,
            "box_xyxy_normalized": list(best["box"]),
            "box_source": best["box_source"],
            "license": metadata["License"].strip(),
            "license_canonical": canonical_license(metadata["License"]),
            "author": metadata["Author"].strip(),
            "title": metadata["Title"].strip(),
            "original_url": metadata["OriginalURL"].strip(),
            "original_landing_url": metadata["OriginalLandingURL"].strip(),
            "rotation": 0,
        })

    summary = {
        "split": split,
        "label_name": "Human hand",
        "label_mid": hand_mid,
        "candidate_image_count": len(candidate_ids),
        "eligible_image_count": len(eligible),
        "allowed_license": allowed_license,
        "rejected_counts": rejected,
    }
    return hand_mid, eligible, summary


def make_square_hand_crop(
    image: Image.Image,
    box_xyxy_normalized: list[float],
    context_scale: float = DEFAULT_CONTEXT_SCALE,
    output_size: int = IMAGE_SIZE,
) -> Image.Image:
    if not 1.0 <= context_scale <= 3.0:
        raise ValueError("context_scale must be in [1.0,3.0].")
    image = ImageOps.exif_transpose(image).convert("RGB")
    width, height = image.size
    x_min, y_min, x_max, y_max = box_xyxy_normalized
    left, right = x_min * width, x_max * width
    top, bottom = y_min * height, y_max * height
    box_width, box_height = right - left, bottom - top
    if min(box_width, box_height) < 8.0:
        raise ValueError("Hand box is too small to form a reliable ROI.")
    side = max(16, int(round(max(box_width, box_height) * context_scale)))
    center_x, center_y = (left + right) / 2.0, (top + bottom) / 2.0
    crop_left = int(round(center_x - side / 2.0))
    crop_top = int(round(center_y - side / 2.0))
    canvas = Image.new("RGB", (side, side), (128, 128, 128))
    source_left, source_top = max(0, crop_left), max(0, crop_top)
    source_right, source_bottom = min(width, crop_left + side), min(height, crop_top + side)
    if source_right <= source_left or source_bottom <= source_top:
        raise ValueError("Hand box falls outside the decoded image.")
    piece = image.crop((source_left, source_top, source_right, source_bottom))
    canvas.paste(piece, (source_left - crop_left, source_top - crop_top))
    return canvas.resize((output_size, output_size), Image.Resampling.BILINEAR)




def make_runtime_square_hand_crop(
    image: Image.Image,
    box_xyxy_normalized: list[float],
    context_scale: float = 1.6,
    minimum_crop_px: int = 64,
    output_size: int = IMAGE_SIZE,
) -> tuple[Image.Image, tuple[int, int, int]]:
    """Build the same bounded square ROI used by Android HandRoiCrop.

    Unlike the dataset-authoring crop above, runtime crops never extend beyond
    the camera frame: their side is capped by min(width, height), and their
    origin is rounded like Kotlin roundToInt() then clamped to the valid image rectangle.
    """
    if not 1.0 <= context_scale <= 3.0:
        raise ValueError("context_scale must be in [1.0,3.0].")
    if minimum_crop_px < 1 or output_size < 1:
        raise ValueError("minimum_crop_px and output_size must be positive.")
    image = ImageOps.exif_transpose(image).convert("RGB")
    width, height = image.size
    x_min, y_min, x_max, y_max = box_xyxy_normalized
    if not all(0.0 <= value <= 1.0 for value in (x_min, y_min, x_max, y_max)):
        raise ValueError("Hand box coordinates must be normalized to [0,1].")
    if x_max <= x_min or y_max <= y_min:
        raise ValueError("Hand box has zero or negative area.")

    left, right = x_min * width, x_max * width
    top, bottom = y_min * height, y_max * height
    box_width, box_height = right - left, bottom - top
    if min(box_width, box_height) < 8.0:
        raise ValueError("Hand box is too small to form a reliable ROI.")

    requested = math.ceil(max(box_width, box_height) * context_scale)
    side = min(max(requested, minimum_crop_px), min(width, height))
    center_x, center_y = (left + right) * 0.5, (top + bottom) * 0.5
    # Android HandRoiCrop uses Kotlin Float.roundToInt() for the crop origin:
    # nearest integer, ties toward +infinity (the size uses ceil, above).
    crop_left = min(max(math.floor(center_x - side * 0.5 + 0.5), 0), width - side)
    crop_top = min(max(math.floor(center_y - side * 0.5 + 0.5), 0), height - side)
    crop = image.crop((crop_left, crop_top, crop_left + side, crop_top + side))
    resized = crop.resize((output_size, output_size), Image.Resampling.BILINEAR)
    return resized, (crop_left, crop_top, side)

def find_image(images_dir: Path, split: str, image_id: str) -> Path | None:
    for path in (
        images_dir / f"{image_id}.jpg",
        images_dir / split / f"{image_id}.jpg",
    ):
        if path.is_file():
            return path
    return None


def select_candidates(eligible: list[dict], maximum: int, seed: int) -> list[dict]:
    if maximum < 1:
        raise ValueError("maximum must be positive.")
    ordered = sorted(eligible, key=lambda item: item["source_image_id"])
    if len(ordered) <= maximum:
        return ordered
    rng = random.Random(seed)
    selected_ids = {item["source_image_id"] for item in rng.sample(ordered, maximum)}
    return [item for item in ordered if item["source_image_id"] in selected_ids]


def prepare_hand_rois(
    split: str,
    boxes_csv: Path,
    class_descriptions_csv: Path,
    image_metadata_csv: Path,
    images_dir: Path | None,
    output_dir: Path | None,
    max_samples: int = 512,
    min_samples: int = 32,
    seed: int = 20261204,
    allowed_license: str = DEFAULT_LICENSE,
    context_scale: float = DEFAULT_CONTEXT_SCALE,
    image_list_output: Path | None = None,
    image_list_only: bool = False,
) -> dict:
    hand_mid, eligible, summary = collect_hand_candidates(
        split, boxes_csv, class_descriptions_csv, image_metadata_csv, allowed_license
    )
    candidates = select_candidates(eligible, max_samples, seed)
    if image_list_only:
        if image_list_output is None:
            raise ValueError("image_list_only requires image_list_output.")
        image_list_output.parent.mkdir(parents=True, exist_ok=True)
        image_list_output.write_text(
            "".join(f"{split}/{item['source_image_id']}\n" for item in candidates),
            encoding="utf-8",
        )
        return {
            **summary,
            "status": "IMAGE_LIST_READY",
            "selected_image_count": len(candidates),
            "image_list": str(image_list_output.resolve()),
        }
    if images_dir is None or not images_dir.is_dir() or output_dir is None:
        raise ValueError("Existing images_dir and output_dir are required to prepare crops.")
    if output_dir.exists() and any(output_dir.iterdir()):
        raise FileExistsError(f"Output directory must be empty: {output_dir}")
    output_dir.mkdir(parents=True, exist_ok=True)

    manifest = {
        "schema_version": 1,
        "status": "FAILED",
        "dataset": "Open Images V7",
        "annotation_scope": "human_hand_bounding_boxes_only",
        "landmark_ground_truth_available": False,
        "validation_scope": "calibration_and_fp32_vs_int8_parity_only",
        "split": split,
        "label_name": "Human hand",
        "label_mid": hand_mid,
        "license_filter": allowed_license,
        "context_scale": context_scale,
        "output_size": [IMAGE_SIZE, IMAGE_SIZE],
        "seed": seed,
        "selected_count": len(candidates),
        "saved_count": 0,
        "attribution_notice": (
            "Each output is a modified derivative: square ROI from an annotated "
            "Human hand bounding box, padded where necessary and resized to 256x256."
        ),
        "license_warning": (
            "Open Images metadata lists per-image licenses; independently verify "
            "the license terms for retained sources before reuse or redistribution."
        ),
        "rejected_counts": summary["rejected_counts"],
        "missing_downloaded_images": 0,
        "crop_errors": [],
        "samples": [],
    }
    for item in candidates:
        source_path = find_image(images_dir, split, item["source_image_id"])
        if source_path is None:
            manifest["missing_downloaded_images"] += 1
            continue
        filename = f"{item['source_image_id']}.jpg"
        destination = output_dir / filename
        try:
            with Image.open(source_path) as source:
                crop = make_square_hand_crop(
                    source, item["box_xyxy_normalized"], context_scale=context_scale
                )
            crop.save(destination, format="JPEG", quality=95, optimize=True)
            manifest["samples"].append({
                **item,
                "file": filename,
                "crop_sha256": sha256_file(destination),
                "source_image_sha256": sha256_file(source_path),
                "modified": "cropped to square annotated hand ROI and resized to 256x256",
            })
        except Exception as exc:
            manifest["crop_errors"].append({
                "source_image_id": item["source_image_id"],
                "error": f"{type(exc).__name__}: {exc}",
            })

    manifest["saved_count"] = len(manifest["samples"])
    manifest["summary"] = summary
    manifest["status"] = "PASS" if manifest["saved_count"] >= min_samples else "FAILED"
    manifest_path = output_dir / MANIFEST_NAME
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    if manifest["status"] != "PASS":
        raise RuntimeError(
            f"Only {manifest['saved_count']} hand crops were prepared; "
            f"minimum required is {min_samples}. See {manifest_path}."
        )
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split", choices=("train", "validation", "test"), required=True)
    parser.add_argument("--boxes-csv", type=Path, required=True)
    parser.add_argument("--class-descriptions-csv", type=Path, required=True)
    parser.add_argument("--image-metadata-csv", type=Path, required=True)
    parser.add_argument("--images-dir", type=Path)
    parser.add_argument("--output-dir", type=Path)
    parser.add_argument("--image-list-output", type=Path)
    parser.add_argument("--image-list-only", action="store_true")
    parser.add_argument("--max-samples", type=int, default=512)
    parser.add_argument("--min-samples", type=int, default=32)
    parser.add_argument("--seed", type=int, default=20261204)
    parser.add_argument("--allowed-license", default=DEFAULT_LICENSE)
    parser.add_argument("--context-scale", type=float, default=DEFAULT_CONTEXT_SCALE)
    args = parser.parse_args()
    if args.max_samples < 1 or args.min_samples < 1:
        parser.error("sample limits must be positive.")
    if not 1.0 <= args.context_scale <= 3.0:
        parser.error("context scale must be in [1.0,3.0].")
    try:
        report = prepare_hand_rois(
            split=args.split,
            boxes_csv=args.boxes_csv,
            class_descriptions_csv=args.class_descriptions_csv,
            image_metadata_csv=args.image_metadata_csv,
            images_dir=args.images_dir,
            output_dir=args.output_dir,
            max_samples=args.max_samples,
            min_samples=args.min_samples,
            seed=args.seed,
            allowed_license=args.allowed_license,
            context_scale=args.context_scale,
            image_list_output=args.image_list_output,
            image_list_only=args.image_list_only,
        )
        print(json.dumps(report, indent=2))
        return 0
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
