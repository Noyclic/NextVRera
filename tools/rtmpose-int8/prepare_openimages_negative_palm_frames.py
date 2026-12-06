#!/usr/bin/env python3
"""Build a licensed Open Images validation set with explicit human-verified no-hand labels.

Only explicit confidence=0 labels from human verification sources are accepted.
Absence of an annotation is never treated as a negative. Images with any Human
hand box, a conflicting confidence=1 label, a positive hand ROI, disallowed
licence, non-validation metadata, non-zero rotation, or missing attribution are
excluded. The output is full-frame RGB 256x256 letterboxed input for the Qualcomm
palm detector; it is not redistributed by this script.
"""
from __future__ import annotations

import argparse
import csv
import json
import sys
from pathlib import Path

from PIL import Image

import prepare_openimages_hand_rois as roi_tool
import prepare_openimages_palm_frames as frame_tool

NEGATIVE_MANIFEST_NAME = "openimages_negative_palm_frames_manifest.json"
HUMAN_VERIFICATION_SOURCES = frozenset({"verification", "crowdsource-verification"})


def read_hand_evidence(
    labels_csv: Path, hand_mid: str
) -> tuple[dict[str, set[int]], dict[str, set[str]], dict[str, list[dict]], dict]:
    evidence: dict[str, set[int]] = {}
    evidence_sources: dict[str, set[str]] = {}
    evidence_rows: dict[str, list[dict]] = {}
    counts = {
        "human_verified_rows": 0,
        "explicit_absent_rows": 0,
        "explicit_present_rows": 0,
        "invalid_confidence_rows": 0,
        "ignored_non_human_sources": 0,
        "ignored_other_classes": 0,
    }
    with roi_tool.open_csv_text(labels_csv) as handle:
        reader = csv.DictReader(handle)
        required = {"ImageID", "Source", "LabelName", "Confidence"}
        missing = required.difference(reader.fieldnames or [])
        if missing:
            raise ValueError(f"Human image-label CSV is missing columns: {sorted(missing)}")
        for row_number, row in enumerate(reader, start=2):
            if row.get("LabelName", "").strip() != hand_mid:
                counts["ignored_other_classes"] += 1
                continue
            source = row.get("Source", "").strip().casefold()
            if source not in HUMAN_VERIFICATION_SOURCES:
                counts["ignored_non_human_sources"] += 1
                continue
            image_id = row.get("ImageID", "").strip()
            if not image_id:
                counts["invalid_confidence_rows"] += 1
                continue
            try:
                confidence_value = float(row.get("Confidence", ""))
            except (TypeError, ValueError):
                counts["invalid_confidence_rows"] += 1
                continue
            if confidence_value not in (0.0, 1.0):
                counts["invalid_confidence_rows"] += 1
                continue
            confidence = int(confidence_value)
            evidence.setdefault(image_id, set()).add(confidence)
            evidence_sources.setdefault(image_id, set()).add(source)
            evidence_rows.setdefault(image_id, []).append({
                "row_number": row_number,
                "source": source,
                "label_name": "Human hand",
                "label_mid": hand_mid,
                "confidence": confidence,
            })
            counts["human_verified_rows"] += 1
            if confidence == 0:
                counts["explicit_absent_rows"] += 1
            else:
                counts["explicit_present_rows"] += 1
    return evidence, evidence_sources, evidence_rows, counts


def read_hand_box_image_ids(boxes_csv: Path, hand_mid: str) -> set[str]:
    ids: set[str] = set()
    with roi_tool.open_csv_text(boxes_csv) as handle:
        reader = csv.DictReader(handle)
        required = {"ImageID", "LabelName"}
        missing = required.difference(reader.fieldnames or [])
        if missing:
            raise ValueError(f"Validation boxes CSV is missing columns: {sorted(missing)}")
        for row in reader:
            if row.get("LabelName", "").strip() == hand_mid:
                image_id = row.get("ImageID", "").strip()
                if image_id:
                    ids.add(image_id)
    return ids


def read_positive_manifest_ids(path: Path) -> set[str]:
    manifest = json.loads(path.read_text(encoding="utf-8"))
    samples = manifest.get("samples")
    if not isinstance(samples, list):
        raise ValueError("Positive hand manifest must contain a samples array.")
    return {
        str(sample["source_image_id"])
        for sample in samples
        if isinstance(sample, dict) and sample.get("source_image_id")
    }


def collect_negative_candidates(
    labels_csv: Path,
    boxes_csv: Path,
    class_descriptions_csv: Path,
    image_metadata_csv: Path,
    positive_hand_manifest: Path,
    split: str = "validation",
    allowed_license: str = roi_tool.DEFAULT_LICENSE,
) -> tuple[str, list[dict], dict]:
    if split != "validation":
        raise ValueError("Verified negative Palm frames are restricted to the validation split.")
    for path in (labels_csv, boxes_csv, class_descriptions_csv, image_metadata_csv, positive_hand_manifest):
        if not path.is_file():
            raise FileNotFoundError(path)

    hand_mid = roi_tool.read_human_hand_mid(class_descriptions_csv)
    evidence, evidence_sources, evidence_rows, label_counts = read_hand_evidence(labels_csv, hand_mid)
    hand_box_ids = read_hand_box_image_ids(boxes_csv, hand_mid)
    positive_ids = read_positive_manifest_ids(positive_hand_manifest)

    explicit_absent = {image_id for image_id, values in evidence.items() if values == {0}}
    conflicting = {image_id for image_id, values in evidence.items() if values == {0, 1}}
    explicitly_present = {image_id for image_id, values in evidence.items() if 1 in values}
    rejected = {
        "not_explicit_human_verified_absent": len(evidence) - len(explicit_absent),
        "conflicting_positive_and_negative_evidence": len(conflicting),
        "has_human_hand_box": 0,
        "overlaps_positive_hand_manifest": 0,
        "missing_metadata": 0,
        "wrong_subset": 0,
        "license_mismatch": 0,
        "rotation_not_zero": 0,
        "missing_attribution": 0,
    }

    candidate_ids = explicit_absent - explicitly_present
    with_box = candidate_ids & hand_box_ids
    rejected["has_human_hand_box"] = len(with_box)
    candidate_ids -= with_box
    positive_overlap = candidate_ids & positive_ids
    rejected["overlaps_positive_hand_manifest"] = len(positive_overlap)
    candidate_ids -= positive_overlap

    metadata_by_id: dict[str, dict] = {}
    with roi_tool.open_csv_text(image_metadata_csv) as handle:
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
        if metadata.get("Subset", "").strip().casefold() != "validation":
            rejected["wrong_subset"] += 1
            continue
        if roi_tool.canonical_license(metadata.get("License", "")) != roi_tool.canonical_license(allowed_license):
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
        eligible.append({
            "source_image_id": image_id,
            "source_split": "validation",
            "label_name": "Human hand",
            "label_mid": hand_mid,
            "negative_confidence": 0,
            "negative_sources": sorted({
                row["source"] for row in evidence_rows.get(image_id, []) if row["confidence"] == 0
            }),
            "negative_evidence_rows": [
                dict(row) for row in evidence_rows.get(image_id, []) if row["confidence"] == 0
            ],
            "license": metadata["License"].strip(),
            "license_canonical": roi_tool.canonical_license(metadata["License"]),
            "author": metadata["Author"].strip(),
            "title": metadata["Title"].strip(),
            "original_url": metadata["OriginalURL"].strip(),
            "original_landing_url": metadata["OriginalLandingURL"].strip(),
            "rotation": 0,
        })

    summary = {
        "split": "validation",
        "label_name": "Human hand",
        "label_mid": hand_mid,
        "negative_evidence": "explicit confidence=0 from verification/crowdsource-verification only",
        "human_label_counts": label_counts,
        "explicit_absent_count": len(explicit_absent),
        "eligible_image_count": len(eligible),
        "allowed_license": allowed_license,
        "input_sha256": {
            "human_image_labels_csv": roi_tool.sha256_file(labels_csv),
            "human_hand_boxes_csv": roi_tool.sha256_file(boxes_csv),
            "class_descriptions_csv": roi_tool.sha256_file(class_descriptions_csv),
            "image_metadata_csv": roi_tool.sha256_file(image_metadata_csv),
            "positive_hand_manifest": roi_tool.sha256_file(positive_hand_manifest),
        },
        "rejected_counts": rejected,
    }
    return hand_mid, eligible, summary


def make_negative_image_list(candidates: list[dict], output: Path, min_samples: int) -> dict:
    if min_samples < 1:
        raise ValueError("min_samples must be positive.")
    if len(candidates) < min_samples:
        raise RuntimeError(
            f"Only {len(candidates)} eligible verified negatives; at least {min_samples} are required."
        )
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        "".join(f"validation/{item['source_image_id']}\n" for item in candidates),
        encoding="utf-8",
    )
    return {"selected_count": len(candidates), "image_list": str(output.resolve())}


def prepare_negative_frames(
    candidates: list[dict],
    hand_mid: str,
    summary: dict,
    images_dir: Path,
    output_dir: Path,
    min_samples: int,
) -> dict:
    if not images_dir.is_dir():
        raise FileNotFoundError(images_dir)
    if output_dir.exists() and any(output_dir.iterdir()):
        raise FileExistsError(f"Output directory must be empty: {output_dir}")
    output_dir.mkdir(parents=True, exist_ok=True)

    frames, missing = [], []
    for item in candidates:
        source_path = roi_tool.find_image(images_dir, "validation", item["source_image_id"])
        if source_path is None:
            missing.append(item["source_image_id"])
            continue
        with Image.open(source_path) as source:
            canvas, geometry = frame_tool.letterbox_image(source)
        filename = f"{item['source_image_id']}.png"
        destination = output_dir / filename
        canvas.save(destination, format="PNG")
        frames.append({
            **item,
            "file": filename,
            "sha256": roi_tool.sha256_file(destination),
            "geometry": geometry,
        })
    if missing:
        raise FileNotFoundError(
            f"{len(missing)} verified negative source image(s) missing from {images_dir}: {missing[:5]}"
        )
    if len(frames) < min_samples:
        raise RuntimeError(
            f"Only {len(frames)} negative Palm frames were decoded; at least {min_samples} are required."
        )

    manifest = {
        "format": "NextVRera Open Images human-verified negative palm-detector frames",
        "version": 1,
        "split": "validation",
        "input_size": frame_tool.INPUT_SIZE,
        "preprocessing": "RGB, bilinear resize preserving aspect ratio (floor), centered black padding",
        "frame_count": len(frames),
        "source_image_ids": [item["source_image_id"] for item in frames],
        "negative_evidence": {
            "label_name": "Human hand",
            "label_mid": hand_mid,
            "confidence": 0,
            "accepted_sources": sorted({source for frame in frames for source in frame["negative_sources"]}),
            "annotation_semantics": "explicit human-verified negative label; missing annotation is not negative evidence",
        },
        "source_summary": summary,
        "frames": frames,
        "limitations": [
            "Image-level class absence is not a pixel-level annotation of every possible hand-like object.",
            "Only explicit human verification confidence=0 labels were used; machine labels and missing labels were ignored.",
            "Per-image source URLs, authors and licenses are retained in this manifest.",
            "Images are derived from Open Images and must not be redistributed.",
        ],
    }
    (output_dir / NEGATIVE_MANIFEST_NAME).write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--labels-csv", type=Path, required=True)
    parser.add_argument("--boxes-csv", type=Path, required=True)
    parser.add_argument("--class-descriptions-csv", type=Path, required=True)
    parser.add_argument("--image-metadata-csv", type=Path, required=True)
    parser.add_argument("--positive-hand-manifest", type=Path, required=True)
    parser.add_argument("--split", choices=("validation",), default="validation")
    parser.add_argument("--allowed-license", default=roi_tool.DEFAULT_LICENSE)
    parser.add_argument("--max-samples", type=int, default=128)
    parser.add_argument("--min-samples", type=int, default=32)
    parser.add_argument("--seed", type=int, default=20261205)
    parser.add_argument("--image-list-output", type=Path)
    parser.add_argument("--image-list-only", action="store_true")
    parser.add_argument("--images-dir", type=Path)
    parser.add_argument("--output-dir", type=Path)
    args = parser.parse_args()
    if args.max_samples < 1 or args.min_samples < 1:
        parser.error("sample limits must be positive.")
    if args.image_list_only and args.image_list_output is None:
        parser.error("--image-list-only requires --image-list-output.")
    if not args.image_list_only and (args.images_dir is None or args.output_dir is None):
        parser.error("frame preparation requires --images-dir and --output-dir.")
    try:
        hand_mid, eligible, summary = collect_negative_candidates(
            args.labels_csv, args.boxes_csv, args.class_descriptions_csv,
            args.image_metadata_csv, args.positive_hand_manifest, args.split, args.allowed_license,
        )
        candidates = roi_tool.select_candidates(eligible, args.max_samples, args.seed)
        if args.image_list_only:
            result = make_negative_image_list(candidates, args.image_list_output, args.min_samples)
            result.update({"status": "IMAGE_LIST_READY", "summary": summary})
        else:
            result = prepare_negative_frames(
                candidates, hand_mid, summary, args.images_dir, args.output_dir, args.min_samples
            )
            result["status"] = "PASS"
        print(json.dumps(result, indent=2))
        return 0
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
