#!/usr/bin/env python3
"""Prepare licensed Open Images label-negative candidates for manual visual review.

Only explicit image-level confidence=0 labels from human verification sources are
accepted as candidates. This is NOT a pixel-level guarantee that no hand is visible.
Every frame requires a completed, hash-bound human visual review before Palm FPR
evaluation. Images with hand boxes, conflicting labels, positive ROI overlap,
disallowed licence, non-validation metadata, non-zero rotation, or missing
attribution are excluded. Source images are not redistributed by this script.
"""
from __future__ import annotations

import argparse
import base64
import csv
import json
import sys
from pathlib import Path

from PIL import Image

import prepare_openimages_hand_rois as roi_tool
import prepare_openimages_palm_frames as frame_tool

NEGATIVE_MANIFEST_NAME = "openimages_negative_palm_frames_manifest.json"
NEGATIVE_REVIEW_TEMPLATE_NAME = "openimages_negative_palm_frames_review.template.json"
NEGATIVE_REVIEW_PAGE_NAME = "openimages_negative_palm_review.html"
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


def read_previous_review_image_ids(path: Path) -> tuple[set[str], str]:
    """Load every source ID from a completed review so a new sample is disjoint."""
    if not path.is_file():
        raise FileNotFoundError(path)
    payload = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(payload, dict):
        raise ValueError("Previous review must be a JSON object.")
    if payload.get("format") != "NextVRera Palm negative-candidate visual review":
        raise ValueError("Previous review has an unknown format.")
    if payload.get("version") != 1 or payload.get("status") != "complete":
        raise ValueError("Previous review must use version 1 and status=complete.")
    if payload.get("method") != "human_visual_inspection" or not str(payload.get("reviewer", "")).strip():
        raise ValueError("Previous review must identify a human reviewer and method.")
    manifest_hash = payload.get("candidate_manifest_sha256")
    if not isinstance(manifest_hash, str) or len(manifest_hash) != 64 or any(
        char not in "0123456789abcdef" for char in manifest_hash.lower()
    ):
        raise ValueError("Previous review has an invalid candidate manifest SHA-256.")
    decisions = payload.get("frame_decisions")
    if not isinstance(decisions, list) or not decisions:
        raise ValueError("Previous review must contain a non-empty frame_decisions array.")
    ids: set[str] = set()
    allowed_decisions = {"no_hand_visible", "hand_visible", "uncertain"}
    for index, item in enumerate(decisions):
        if not isinstance(item, dict):
            raise ValueError(f"Previous review frame_decisions[{index}] must be an object.")
        image_id = item.get("source_image_id")
        if not isinstance(image_id, str) or not image_id or any(
            char not in "0123456789abcdef" for char in image_id.lower()
        ):
            raise ValueError(f"Previous review frame_decisions[{index}] has an invalid source_image_id.")
        if image_id in ids:
            raise ValueError(f"Previous review contains duplicate source_image_id: {image_id}")
        if item.get("file") != f"{image_id}.png":
            raise ValueError(f"Previous review frame filename does not match source_image_id: {image_id}")
        frame_hash = item.get("sha256")
        if not isinstance(frame_hash, str) or len(frame_hash) != 64 or any(
            char not in "0123456789abcdef" for char in frame_hash.lower()
        ):
            raise ValueError(f"Previous review frame has an invalid SHA-256: {image_id}")
        if item.get("decision") not in allowed_decisions:
            raise ValueError(f"Previous review contains an invalid decision for {image_id}.")
        ids.add(image_id)
    return ids, roi_tool.sha256_file(path)


def collect_negative_candidates(
    labels_csv: Path,
    boxes_csv: Path,
    class_descriptions_csv: Path,
    image_metadata_csv: Path,
    positive_hand_manifest: Path,
    split: str = "validation",
    allowed_license: str = roi_tool.DEFAULT_LICENSE,
    exclude_previous_image_ids: set[str] | None = None,
    previous_review_sha256: str | None = None,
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
        "overlaps_previous_negative_review": 0,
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

    previous_ids = exclude_previous_image_ids or set()
    previous_overlap = candidate_ids & previous_ids
    rejected["overlaps_previous_negative_review"] = len(previous_overlap)
    candidate_ids -= previous_overlap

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
            **({"previous_negative_review_json": previous_review_sha256} if previous_review_sha256 else {}),
        },
        "excluded_previous_review_image_count": len(previous_ids),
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


def write_review_contact_sheets(frames: list[dict], output_dir: Path) -> list[str]:
    """Create paged contact sheets so every candidate can be visually inspected."""
    from PIL import ImageDraw

    columns, rows = 4, 4
    page_size = columns * rows
    tile_width, tile_height = 304, 292
    sheet_names: list[str] = []
    for page_index in range(0, len(frames), page_size):
        page = frames[page_index:page_index + page_size]
        sheet = Image.new("RGB", (columns * tile_width, rows * tile_height), (245, 245, 245))
        draw = ImageDraw.Draw(sheet)
        for local_index, frame in enumerate(page):
            source = output_dir / frame["file"]
            with Image.open(source) as image:
                thumbnail = image.convert("RGB")
                thumbnail.thumbnail((256, 256), Image.Resampling.LANCZOS)
                x = (local_index % columns) * tile_width + 24
                y = (local_index // columns) * tile_height + 8
                sheet.paste(thumbnail, (x, y))
                draw.rectangle((x - 1, y - 1, x + 256, y + 256), outline=(50, 50, 50), width=1)
                draw.text((x, y + 262), f'{frame["source_image_id"]} | {frame["file"]}'[:46], fill=(0, 0, 0))
        page_number = page_index // page_size + 1
        name = f"openimages_negative_palm_review_{page_number:03d}.jpg"
        sheet.save(output_dir / name, format="JPEG", quality=92, optimize=True)
        sheet_names.append(name)
    return sheet_names


def write_visual_review_template(output_dir: Path, manifest_path: Path, frames: list[dict]) -> dict:
    """Bind the human review template to the exact candidate manifest and image hashes."""
    template = {
        "format": "NextVRera Palm negative-candidate visual review",
        "version": 1,
        "status": "pending",
        "reviewer": "",
        "reviewed_at_utc": "",
        "method": "human_visual_inspection",
        "candidate_manifest_sha256": roi_tool.sha256_file(manifest_path),
        "frame_decisions": [
            {
                "source_image_id": frame["source_image_id"],
                "file": frame["file"],
                "sha256": frame["sha256"],
                "decision": "pending",
            }
            for frame in frames
        ],
    }
    template_path = output_dir / NEGATIVE_REVIEW_TEMPLATE_NAME
    template_path.write_text(json.dumps(template, indent=2) + "\n", encoding="utf-8")
    return {
        "status": "pending",
        "template": template_path.name,
        "candidate_manifest_sha256": template["candidate_manifest_sha256"],
        "frame_count": len(frames),
    }


def write_visual_review_page(output_dir: Path, template_path: Path, frames: list[dict]) -> dict:
    """Create a self-contained offline review page; decisions remain with the human reviewer."""
    template = json.loads(template_path.read_text(encoding="utf-8"))
    page_data = {
        "template": template,
        "frames": [
            {
                "source_image_id": frame["source_image_id"],
                "file": frame["file"],
                "sha256": frame["sha256"],
                "image_base64": base64.b64encode(
                    (output_dir / frame["file"]).read_bytes()
                ).decode("ascii"),
            }
            for frame in frames
        ],
    }
    payload = (
        json.dumps(page_data, ensure_ascii=False)
        .replace("&", "\\u0026")
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    )
    page = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="light">
<title>NextVRera Palm negative-candidate review</title>
<style>
:root { color-scheme: light; font-family: system-ui, sans-serif; background: #f3f5f8; color: #172033; }
body { margin: 0; padding: 18px; }
main { max-width: 1100px; margin: 0 auto; }
header, .review-controls, .card { background: white; border: 1px solid #d8deea; border-radius: 12px; }
header { padding: 18px; margin-bottom: 16px; }
h1 { margin: 0 0 8px; font-size: 1.35rem; }
p { line-height: 1.5; }
.note { color: #4a5870; margin: 6px 0; }
.review-controls { padding: 16px; margin-bottom: 16px; display: grid; gap: 12px; }
label { font-weight: 600; }
input[type=text] { box-sizing: border-box; width: 100%; max-width: 480px; padding: 10px 12px; border: 1px solid #aeb9ca; border-radius: 8px; font: inherit; }
.ack { display: flex; align-items: flex-start; gap: 10px; font-weight: 500; }
.ack input { margin-top: 4px; }
#summary { font-weight: 700; margin: 0; }
#frames { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 340px), 1fr)); gap: 14px; }
.card { padding: 12px; min-width: 0; }
.card img { display: block; width: 100%; aspect-ratio: 1; object-fit: contain; background: #101725; border-radius: 8px; }
.frame-label { font-weight: 700; margin: 10px 0 4px; overflow-wrap: anywhere; }
.frame-hash { color: #627089; font: 0.75rem ui-monospace, monospace; overflow-wrap: anywhere; }
.decisions { display: grid; grid-template-columns: repeat(3, 1fr); gap: 6px; margin-top: 12px; }
.decisions button { min-height: 46px; border: 1px solid #b8c2d2; border-radius: 8px; background: #fff; color: #24314a; font: inherit; font-size: 0.86rem; padding: 7px; cursor: pointer; }
.decisions button[aria-pressed=true] { border: 2px solid #1557b0; background: #e8f1ff; color: #103c79; font-weight: 700; }
button:focus-visible, input:focus-visible { outline: 3px solid #79a9f5; outline-offset: 2px; }
#export { min-height: 48px; padding: 10px 16px; border: 0; border-radius: 8px; background: #1557b0; color: white; font: inherit; font-weight: 700; cursor: pointer; }
#export:disabled { background: #8995a8; cursor: not-allowed; }
.footer { color: #5e6a80; font-size: .88rem; overflow-wrap: anywhere; }
@media (max-width: 480px) { body { padding: 10px; } header, .review-controls { padding: 13px; } .decisions { grid-template-columns: 1fr; } }
</style>
</head>
<body>
<main>
<header>
  <h1>NextVRera — Palm negative-candidate visual review</h1>
  <p class="note"><b>Review target:</b> decide whether a human <b>HAND</b> is visible, not whether any arm-like body part is visible. Mark <b>Hand visible</b> when you can identify a palm, the back of a hand, fingers, or any recognizable hand fragment (including cropped or partly occluded hands). A bare upper arm, forearm, or wrist with no visible palm, fingers, or hand shape is <b>No hand visible</b>. Choose <b>Uncertain</b> when blur, occlusion, cropping, or perspective makes it impossible to tell whether the fragment is a hand; do not guess. Inspect every image at full size. This offline page makes no model predictions.</p>
  <p class="footer">The exported decisions are bound to the candidate manifest and each PNG SHA-256. Do not edit the images after this page is generated.</p>
</header>
<section class="review-controls" aria-label="Review details">
  <label for="reviewer">Human reviewer</label>
  <input id="reviewer" type="text" autocomplete="name" placeholder="Enter your name or reviewer ID">
  <label class="ack"><input id="confirm" type="checkbox"> I personally inspected every displayed image at full size and selected a decision for each one.</label>
  <p id="summary" aria-live="polite">Loading review set…</p>
  <button id="export" type="button" disabled>Export completed review JSON</button>
  <p class="footer">Export is enabled only after all images have a decision, the reviewer is identified, and the review confirmation is checked. At least one image must be marked No hand visible.</p>
</section>
<section id="frames" aria-label="Candidate images"></section>
<p class="footer" id="manifest-hash"></p>
</main>
<script id="review-data" type="application/json">__REVIEW_PAYLOAD__</script>
<script>
(function () {
  "use strict";
  var payload = JSON.parse(document.getElementById("review-data").textContent);
  var decisions = new Map();
  payload.template.frame_decisions.forEach(function (item) {
    decisions.set(item.source_image_id, item.decision);
  });
  var frameRoot = document.getElementById("frames");
  var summary = document.getElementById("summary");
  var reviewer = document.getElementById("reviewer");
  var confirmation = document.getElementById("confirm");
  var exportButton = document.getElementById("export");

  function updateSummary() {
    var counts = { pending: 0, no_hand_visible: 0, hand_visible: 0, uncertain: 0 };
    decisions.forEach(function (value) {
      if (Object.prototype.hasOwnProperty.call(counts, value)) counts[value] += 1;
    });
    summary.textContent = "Reviewed " + (payload.frames.length - counts.pending) + "/" +
      payload.frames.length + " · No hand visible: " + counts.no_hand_visible +
      " · Hand visible: " + counts.hand_visible + " · Uncertain: " + counts.uncertain +
      " · Pending: " + counts.pending;
    exportButton.disabled = counts.pending !== 0 || !reviewer.value.trim() ||
      !confirmation.checked || counts.no_hand_visible === 0;
  }

  var labels = [
    { value: "no_hand_visible", label: "No hand visible" },
    { value: "hand_visible", label: "Hand visible" },
    { value: "uncertain", label: "Uncertain" }
  ];

  payload.frames.forEach(function (frame, index) {
    var card = document.createElement("article");
    card.className = "card";
    var image = document.createElement("img");
    image.loading = "lazy";
    image.alt = "Candidate " + (index + 1) + ": " + frame.source_image_id;
    image.src = "data:image/png;base64," + frame.image_base64;
    card.appendChild(image);

    var label = document.createElement("div");
    label.className = "frame-label";
    label.textContent = (index + 1) + "/" + payload.frames.length + " — " +
      frame.source_image_id + " — " + frame.file;
    card.appendChild(label);

    var digest = document.createElement("div");
    digest.className = "frame-hash";
    digest.textContent = "SHA-256: " + frame.sha256;
    card.appendChild(digest);

    var controls = document.createElement("div");
    controls.className = "decisions";
    labels.forEach(function (choice) {
      var button = document.createElement("button");
      button.type = "button";
      button.textContent = choice.label;
      button.setAttribute("aria-pressed", String(decisions.get(frame.source_image_id) === choice.value));
      button.addEventListener("click", function () {
        decisions.set(frame.source_image_id, choice.value);
        Array.prototype.forEach.call(controls.children, function (control) {
          control.setAttribute("aria-pressed", String(control === button));
        });
        updateSummary();
      });
      controls.appendChild(button);
    });
    card.appendChild(controls);
    frameRoot.appendChild(card);
  });

  reviewer.addEventListener("input", updateSummary);
  confirmation.addEventListener("change", updateSummary);
  document.getElementById("manifest-hash").textContent =
    "Candidate manifest SHA-256: " + payload.template.candidate_manifest_sha256;

  exportButton.addEventListener("click", function () {
    updateSummary();
    if (exportButton.disabled) return;
    var review = Object.assign({}, payload.template, {
      status: "complete",
      reviewer: reviewer.value.trim(),
      reviewed_at_utc: new Date().toISOString(),
      frame_decisions: payload.template.frame_decisions.map(function (item) {
        return Object.assign({}, item, { decision: decisions.get(item.source_image_id) });
      })
    });
    var blob = new Blob([JSON.stringify(review, null, 2) + "\\n"], { type: "application/json" });
    var url = URL.createObjectURL(blob);
    var link = document.createElement("a");
    link.href = url;
    link.download = "openimages_negative_palm_frames_review.json";
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(function () { URL.revokeObjectURL(url); }, 1500);
  });

  updateSummary();
}());
</script>
</body>
</html>
"""
    page_path = output_dir / NEGATIVE_REVIEW_PAGE_NAME
    page_path.write_text(page.replace("__REVIEW_PAYLOAD__", payload), encoding="utf-8")
    return {
        "page": page_path.name,
        "frame_count": len(frames),
        "embedded_image_bytes": sum((output_dir / frame["file"]).stat().st_size for frame in frames),
        "candidate_manifest_sha256": template["candidate_manifest_sha256"],
    }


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
            f"{len(missing)} label-negative candidate source image(s) missing from {images_dir}: {missing[:5]}"
        )
    if len(frames) < min_samples:
        raise RuntimeError(
            f"Only {len(frames)} label-negative Palm candidate frames were decoded; "
            f"at least {min_samples} are required."
        )

    manifest = {
        "format": "NextVRera Open Images label-negative candidate palm-detector frames",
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
            "annotation_semantics": (
                "explicit human-verified image-level confidence=0 label; "
                "not a pixel-level guarantee that no hand is visible"
            ),
        },
        "source_summary": summary,
        "frames": frames,
        "visual_review": {
            "status": "pending",
            "required": True,
            "method": "human_visual_inspection",
            "template": NEGATIVE_REVIEW_TEMPLATE_NAME,
            "review_page": NEGATIVE_REVIEW_PAGE_NAME,
            "contact_sheets": [],
        },
        "limitations": [
            "Open Images confidence=0 is an image-level class label, not a pixel-level guarantee; a frame may still contain a visible hand.",
            "Every candidate must be visually reviewed; only a completed review decision of no_hand_visible may enter Palm false-positive evaluation.",
            "Only explicit human verification confidence=0 labels were used to select candidates; machine labels and missing labels were ignored.",
            "Per-image source URLs, authors and licenses are retained in this manifest.",
            "Images are derived from Open Images and must not be redistributed.",
        ],
    }
    manifest_path = output_dir / NEGATIVE_MANIFEST_NAME
    sheet_names = write_review_contact_sheets(frames, output_dir)
    manifest["visual_review"]["contact_sheets"] = sheet_names
    manifest_path.write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    review_template = write_visual_review_template(output_dir, manifest_path, frames)
    review_page = write_visual_review_page(
        output_dir, output_dir / NEGATIVE_REVIEW_TEMPLATE_NAME, frames
    )
    return {
        **manifest,
        "review_template": review_template,
        "review_page": review_page,
        "contact_sheets": sheet_names,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--labels-csv", type=Path, required=True)
    parser.add_argument("--boxes-csv", type=Path, required=True)
    parser.add_argument("--class-descriptions-csv", type=Path, required=True)
    parser.add_argument("--image-metadata-csv", type=Path, required=True)
    parser.add_argument("--positive-hand-manifest", type=Path, required=True)
    parser.add_argument(
        "--exclude-review-json", type=Path,
        help="Completed prior visual review whose source image IDs must not be sampled again.",
    )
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
        excluded_ids: set[str] | None = None
        previous_review_sha256: str | None = None
        if args.exclude_review_json is not None:
            excluded_ids, previous_review_sha256 = read_previous_review_image_ids(args.exclude_review_json)
        hand_mid, eligible, summary = collect_negative_candidates(
            args.labels_csv, args.boxes_csv, args.class_descriptions_csv,
            args.image_metadata_csv, args.positive_hand_manifest, args.split, args.allowed_license,
            excluded_ids, previous_review_sha256,
        )
        candidates = roi_tool.select_candidates(eligible, args.max_samples, args.seed)
        if args.image_list_only:
            result = make_negative_image_list(candidates, args.image_list_output, args.min_samples)
            result.update({"status": "IMAGE_LIST_READY_LABEL_NEGATIVE_CANDIDATES", "summary": summary})
        else:
            result = prepare_negative_frames(
                candidates, hand_mid, summary, args.images_dir, args.output_dir, args.min_samples
            )
            result["status"] = "CANDIDATES_READY_PENDING_VISUAL_REVIEW"
        print(json.dumps(result, indent=2))
        return 0
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
