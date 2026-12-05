#!/usr/bin/env python3
"""Create deterministic synthetic hand-like crops for exporter plumbing tests only.

These images are deliberately NOT real camera samples and must never be used
for production calibration, accuracy claims, or runtime release decisions.
"""
from __future__ import annotations

import argparse
import random
from pathlib import Path

from PIL import Image, ImageDraw


def draw_hand(path: Path, seed: int, size: int = 256) -> None:
    rng = random.Random(seed)
    background = tuple(rng.randint(18, 75) for _ in range(3))
    skin = (
        rng.randint(150, 235),
        rng.randint(90, 190),
        rng.randint(65, 155),
    )
    highlight = tuple(min(255, channel + rng.randint(8, 24)) for channel in skin)
    image = Image.new("RGB", (size, size), background)
    draw = ImageDraw.Draw(image)

    # Mildly textured background; deterministic and distinct per seed.
    for _ in range(160):
        x, y = rng.randrange(size), rng.randrange(size)
        shade = tuple(min(255, c + rng.randrange(3, 18)) for c in background)
        draw.point((x, y), fill=shade)

    cx = size // 2 + rng.randint(-16, 16)
    cy = int(size * 0.63) + rng.randint(-12, 12)
    palm_w = rng.randint(68, 92)
    palm_h = rng.randint(76, 100)

    # Palm and five slightly varied fingers, including a separated thumb.
    draw.rounded_rectangle(
        (cx - palm_w // 2, cy - palm_h // 2, cx + palm_w // 2, cy + palm_h // 2),
        radius=palm_w // 3,
        fill=skin,
    )
    finger_width = rng.randint(15, 21)
    finger_lengths = [rng.randint(48, 80) for _ in range(4)]
    offsets = [-30, -10, 11, 31]
    for offset, length in zip(offsets, finger_lengths):
        x = cx + offset
        top = cy - palm_h // 2 - length
        draw.rounded_rectangle(
            (x - finger_width // 2, top, x + finger_width // 2, cy - 5),
            radius=finger_width // 2,
            fill=skin,
        )
        draw.ellipse(
            (x - finger_width // 2, top - finger_width // 3,
             x + finger_width // 2, top + finger_width // 2),
            fill=highlight,
        )

    thumb_x = cx - palm_w // 2 - rng.randint(24, 42)
    thumb_y = cy - rng.randint(2, 28)
    draw.rounded_rectangle(
        (thumb_x, thumb_y, cx - palm_w // 3, cy + 18),
        radius=finger_width // 2,
        fill=skin,
    )
    draw.ellipse(
        (thumb_x - 2, thumb_y - finger_width // 3,
         thumb_x + finger_width, thumb_y + finger_width // 2),
        fill=highlight,
    )

    # Small lighting variation keeps inputs from being byte-identical.
    draw.ellipse(
        (cx - palm_w // 4, cy - palm_h // 4,
         cx + palm_w // 4, cy + palm_h // 8),
        outline=highlight,
        width=2,
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    image.save(path, format="PNG", optimize=True)


def build_dataset(root: Path, calibration_count: int, validation_count: int, seed: int) -> None:
    if calibration_count < 2 or validation_count < 2:
        raise ValueError("Smoke fixture needs at least two images in each split.")
    calibration = root / "calibration"
    validation = root / "validation"
    for folder in (calibration, validation):
        if folder.exists() and any(folder.iterdir()):
            raise ValueError(f"Refusing to overwrite non-empty directory: {folder}")
        folder.mkdir(parents=True, exist_ok=True)

    for index in range(calibration_count):
        draw_hand(calibration / f"synthetic_cal_{index:04d}.png", seed + index)
    validation_seed = seed + 1_000_003
    for index in range(validation_count):
        draw_hand(validation / f"synthetic_val_{index:04d}.png", validation_seed + index)

    (root / "SMOKE_ONLY.txt").write_text(
        "SYNTHETIC DATA ONLY. Not real hands, not representative production calibration, "
        "not an accuracy dataset. Any model exported from these crops is smoke-test-only.\n",
        encoding="utf-8",
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--calibration-count", type=int, default=24)
    parser.add_argument("--validation-count", type=int, default=12)
    parser.add_argument("--seed", type=int, default=20261202)
    args = parser.parse_args()
    build_dataset(args.output_dir, args.calibration_count, args.validation_count, args.seed)
    print(
        f"Created smoke-only fixture: {args.calibration_count} calibration and "
        f"{args.validation_count} validation crops under {args.output_dir}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
