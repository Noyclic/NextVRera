#!/usr/bin/env python3
"""Letterbox the source photos behind an Open Images hand-ROI manifest into
256x256 palm-detector input frames.

The Qualcomm MediaPipe palm detector consumes the *whole frame* (RGB, bilinear
resize that preserves the aspect ratio, centred black padding), not a hand crop.
Calibrating or validating it with ROI crops would use the wrong input
distribution, so this script rebuilds full frames from the same licensed source
images that produced the crops. Frames come from the crop manifest's source
image IDs, which keeps the train/validation split and its leakage checks.

Images are never redistributed by this script; per-image licence and
attribution stay in the crop manifest.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import sys
from pathlib import Path

INPUT_SIZE = 256
CROP_MANIFEST_NAME = "openimages_hand_rois_manifest.json"
FRAMES_MANIFEST_NAME = "openimages_palm_frames_manifest.json"
IMAGE_SUFFIXES = (".jpg", ".jpeg", ".png")


def letterbox_geometry(width: int, height: int, size: int = INPUT_SIZE) -> dict:
    """Centered letterbox geometry with integer content size (floor), like the app."""
    if width < 1 or height < 1:
        raise ValueError(f"Image dimensions must be positive, got {width}x{height}.")
    scale = min(size / width, size / height)
    content_width = min(size, max(1, math.floor(width * scale)))
    content_height = min(size, max(1, math.floor(height * scale)))
    return {
        "scale": scale,
        "content_width": content_width,
        "content_height": content_height,
        "pad_left": (size - content_width) // 2,
        "pad_top": (size - content_height) // 2,
    }


def letterbox_image(image, size: int = INPUT_SIZE):
    """Return (RGB size x size canvas, geometry). Padding is black."""
    from PIL import Image

    rgb = image.convert("RGB")
    geometry = letterbox_geometry(rgb.width, rgb.height, size)
    resized = rgb.resize(
        (geometry["content_width"], geometry["content_height"]),
        Image.Resampling.BILINEAR,
    )
    canvas = Image.new("RGB", (size, size), (0, 0, 0))
    canvas.paste(resized, (geometry["pad_left"], geometry["pad_top"]))
    return canvas, geometry


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def find_source_image(images_dir: Path, image_id: str) -> Path | None:
    for suffix in IMAGE_SUFFIXES:
        candidate = images_dir / f"{image_id}{suffix}"
        if candidate.is_file():
            return candidate
    return None


def prepare_frames(manifest_path: Path, images_dir: Path, output_dir: Path) -> dict:
    from PIL import Image

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    split = manifest.get("split")
    if split not in ("train", "validation", "test"):
        raise ValueError(f"Crop manifest has an unexpected split: {split!r}")
    ids = sorted({str(sample["source_image_id"]) for sample in manifest.get("samples", [])})
    if not ids:
        raise ValueError("Crop manifest lists no source images.")

    output_dir.mkdir(parents=True, exist_ok=True)
    frames, missing = [], []
    for image_id in ids:
        source = find_source_image(images_dir, image_id)
        if source is None:
            missing.append(image_id)
            continue
        with Image.open(source) as image:
            canvas, geometry = letterbox_image(image)
        destination = output_dir / f"{image_id}.png"
        canvas.save(destination, format="PNG")
        frames.append({
            "file": destination.name,
            "source_image_id": image_id,
            "sha256": sha256_file(destination),
            "geometry": geometry,
        })
    if missing:
        raise FileNotFoundError(
            f"{len(missing)} source image(s) missing in {images_dir}: {missing[:5]}"
        )

    result = {
        "format": "NextVRera Open Images palm-detector frames",
        "version": 1,
        "split": split,
        "input_size": INPUT_SIZE,
        "preprocessing": "RGB, bilinear resize preserving aspect ratio (floor), centered black padding",
        "frame_count": len(frames),
        "source_image_ids": ids,
        "crop_manifest": manifest_path.name,
        "frames": frames,
        "limitations": [
            "Every frame contains at least one labelled hand; no hand-free frames are included.",
            "Per-image licence and attribution are kept in the crop manifest, not copied here.",
            "Frames are derived from licensed Open Images photos and must not be redistributed.",
        ],
    }
    (output_dir / FRAMES_MANIFEST_NAME).write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8"
    )
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True,
                        help=f"{CROP_MANIFEST_NAME} produced by prepare_openimages_hand_rois.py")
    parser.add_argument("--images-dir", type=Path, required=True,
                        help="Directory with the downloaded source images (<id>.jpg)")
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = prepare_frames(args.manifest, args.images_dir, args.output_dir)
    except Exception as exc:  # fail closed with a readable message
        print(f"error: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2
    print(f"Prepared {result['frame_count']} palm-detector frames ({result['split']}) in {args.output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
