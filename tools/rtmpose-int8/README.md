# RTMPose-M Hand INT8 validation gate

This folder is the first acceptance gate for the RTMPose INT8 workstream.

## Current truth

The checked-in Android RTMPose runner is **FP16 + LiteRT CompiledModel GPU**. The
published `litert-community/RTMPose-Hand-LiteRT` artifact currently documents
`rtmhand_fp16.tflite`, input `[1,3,256,256]`, and two float SimCC outputs
`[1,21,512]`. It is not an INT8 model. Do not rename it or mark it INT8.

RTMPose-Hand is top-down: it predicts one hand in a crop. A full independent
tracker still needs its own palm/ROI detector; MediaPipe observations must not
be used by the standalone provider.

## Gate 1 — inspect the candidate artifact

Install one inspection runtime:

```bash
python -m pip install ai-edge-litert
# alternatively: python -m pip install tensorflow
```

Run:

```bash
python tools/rtmpose-int8/validate_model.py /path/to/rtmpose_hand_int8.tflite --json-out rtmpose-int8-report.json
```

The validator requires:
- one NCHW input `[1,3,256,256]`;
- two ordered SimCC outputs `[1,21,512]`;
- int8/uint8 input and outputs;
- valid affine quantization scales and zero points.

The validator reports only a tensor-contract pass. The exporter additionally
audits operator-connected tensors and rejects a candidate when a compute op is
connected to float16/float32/bfloat16 or unsupported non-integer tensor types
(Quantize/Dequantize boundaries are reported separately; int32/int64/bool are
allowed for accumulators and shape/index plumbing). This is still not proof of QNN support or backend
placement: strict HTP and DSP device tests remain mandatory.

## Remaining acceptance gates

1. Produce a genuinely quantized RTMPose-Hand artifact from the original model
   and representative hand-crop data. Preserve the 21-keypoint SimCC contract.
2. Run numerical parity against the FP16/PyTorch reference on a held-out hand
   image set. Compare decoded pixel coordinates, per-joint error, missing hands,
   and left/right/occlusion cases. Do not accept shape-only correctness.
3. Inspect the complete graph for float activations and unsupported ops.
4. Attempt strict QNN HTP and QNN DSP separately. A failed requested backend
   must remain failed; never silently accept GPU or CPU as a DSP result.
5. Record delegate initialization, graph compilation, operator/partition
   placement (only when the runtime exposes it), warm p50/p95, memory and
   thermal drift on the Redmi Note 13 4G / Snapdragon 685.
6. Only after these gates, add an INT8 runner and register a provider state.
   Keep the existing FP16 GPU runner and MediaPipe path intact as separate options.

## Device-specific caution

Published RTMPose-Hand performance is from other hardware. It does not establish
INT8, QNN, DSP, HTP or performance support on SM6225 / Snapdragon 685.

## Exact upstream source checkpoint

Use the **RTMPose-M Hand** pose checkpoint and config, not the existing FP16 TFLite
file, as the quantization source. `Hand5` is the training-dataset/config identifier;
`rtmpose-m` identifies the model scale/architecture:
- Config: `configs/hand_2d_keypoint/rtmpose/hand5/rtmpose-m_8xb256-210e_hand5-256x256.py`
- Weights: [official MMPose Hand5 checkpoint](https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/rtmpose-m_simcc-hand5_pt-aic-coco_210e-256x256-74fb594_20230320.pth)
- Optional separate detector: [RTMDet-Nano hand checkpoint](https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/rtmdet_nano_8xb32-300e_hand-267f9c8f.pth)

The pose model is top-down and accepts one 256x256 crop. The optional detector
is a separate graph and must not be confused with the pose model. See
[`SOURCE_MODEL.md`](SOURCE_MODEL.md) and [`QUANTIZATION_PLAN.md`](QUANTIZATION_PLAN.md)
for calibration and parity requirements.

## Export-path finding (2026-11-29)

The official MMDeploy MMPose deployment guide lists RTMPose export through its
supported deployment backends, including ONNX Runtime. However, the official
MMDeploy post-training quantization guide documents its PTQ workflow for NCNN;
it does not establish a supported RTMPose-to-TFLite/LiteRT INT8 conversion.
Therefore, do not pass an MMDeploy `--quant` flag and assume it creates a
LiteRT-compatible INT8 file.

References:
- [MMDeploy MMPose deployment support](https://mmdeploy.readthedocs.io/en/stable/04-supported-codebases/mmpose.html)
- [MMDeploy quantization workflow](https://github.com/open-mmlab/mmdeploy/blob/main/docs/en/02-how-to-run/quantize_model.md)
- [MMPose deployment guide](https://mmpose.readthedocs.io/en/latest/user_guides/how_to_deploy.html)

The remaining engineering task is to prove a conversion route that preserves
the RTMPose-M Hand SimCC graph and preprocessing. A candidate ONNX-to-TensorFlow/TFLite
route must be treated as experimental until all of the following pass:
1. FP32 exported graph parity against the original PyTorch checkpoint.
2. TFLite FP32 conversion parity against the exported graph.
3. Full integer PTQ with representative RGB crops and per-tensor metadata.
4. Held-out decoded 21-joint parity against PyTorch and existing FP16 LiteRT.
5. Operator compatibility and strict QNN HTP/DSP placement checks.

The repository intentionally does not claim that such a converter is already
implemented. The validator regression tests run in Android CI but do not
download model weights or create an INT8 artifact.

## Preferred next converter prototype

The preferred prototype is now the direct PyTorch route through Google's
`litert-torch` converter, using PT2E static quantization with representative
hand crops. This is better grounded than assuming MMDeploy's NCNN `--quant`
flag creates TFLite.

The published RTMPose-Hand FP16 reference documents a model-specific
re-authoring step (SafeRMSNorm + GAU broadcast-reduce) before LiteRT conversion.
Reproduce that wrapper and first prove FP32 parity with the official MMPose
RTMPose-M Hand checkpoint (trained on Hand5). Then apply PT2E static calibration and inspect the resulting
artifact. A PT2E conversion succeeding does not guarantee INT8 external I/O or
QNN compatibility; the artifact must pass this repository's validator and
held-out parity tests before it is called an INT8 candidate.

See [QUANTIZATION_PLAN.md](QUANTIZATION_PLAN.md) for the updated route and
[Google LiteRT Torch PT2E API](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md).

## Reproducible exporter smoke workflow

A manually triggered workflow now installs a pinned Linux/Python exporter
environment, downloads the official MMPose v1.3.2 RTMPose-M Hand checkpoint
and config, generates deterministic synthetic crop fixtures, and attempts a
real checkpoint-to-PT2E-to-LiteRT INT8 conversion.

Run it from GitHub Actions → **RTMPose-M Hand INT8 exporter smoke (manual)**.
The resulting artifact is labelled `SMOKE_ONLY_NOT_FOR_RUNTIME`. Synthetic
crops are strictly for testing the conversion plumbing; they are not real
hands, representative production calibration, or an accuracy set. The smoke
mode records parity failures but still rejects invalid INT8 I/O, incorrect
SimCC output shapes, float compute operators, and unsupported tensor types.

See [EXPORT_ENVIRONMENT.md](EXPORT_ENVIRONMENT.md) for the pinned versions and
execution details. A production export still requires genuine runtime crops,
a separate held-out set, parity acceptance and physical QNN HTP/DSP validation.

## Real-crop candidate workflow (manual)

**RTMPose-M Hand INT8 real-crop candidate (manual)** replaces the synthetic smoke
crops with licensed Open Images V7 `Human hand` ROI crops: calibration from the
`train` split and held-out parity crops from the `validation` split (the split
names the quantizer's source-ID leakage check requires). It fetches the box and
metadata CSVs, downloads only the selected images with the official
`downloader.py` (pinned commit and SHA-256), builds the crops with
`prepare_openimages_hand_rois.py`, then runs the real FP32 export and static PTQ
**without** `--smoke-test`. Crop counts and the sampling seed are workflow inputs.

The result is gated on FP32-vs-INT8 parity only. It is not ground-truth landmark
accuracy (Open Images has hand boxes, not 21 keypoints) and it does not show that
the model runs on the Hexagon DSP; both still need a labelled set and the on-device
DSP probe.

Diagnostic `static_wi8_ai16` and `--exclude-ops` sweeps deliberately allow
INT16 and/or FLOAT compute operators for parity investigation. Their graph audit
lists those operators and labels the result `DIAGNOSTIC_GRAPH_PASS`; this is
not a full-integer graph pass and never makes the artifact runtime-eligible.
Unsupported tensor dtypes, malformed affine metadata, and unreadable graph
references remain errors even in diagnostic mode. Crops are kept only as a 3-day workflow artifact; the 14-day result
artifact holds the models, reports and crop manifests (source/licence/attribution),
not the images. The observed checkpoint SHA-256 is recorded in the run summary so
it can be pinned later.

## Palm-detector INT8 candidate (Qualcomm MediaPipe-Hand-Detection)

The Qualcomm palm detector pinned by `litert-dsp-probe` ships float32 I/O, which the
QNN DSP backend rejects, so it needs its own INT8 build. `quantize_palm_detector_litert_ptq.py`
runs static `static_wi8_ai8` PTQ on whole letterboxed 256x256 frames (RGB, bilinear resize,
centred black padding), because that is the detector's input. Calibration uses Open Images
`train`; held-out parity uses source-disjoint `validation` frames. The FP32 and INT8
interpreter outputs must retain the exact tensor shapes `[1,2944,18]` for box/auxiliary
coordinates and `[1,2944,1]` for scores; tensors with extra dimensions or altered rank are
rejected rather than flattened into a misleading comparison.

### Human-reviewed no-hand false-positive evaluation

Every Palm INT8 false-positive evaluation now requires a separate set of
**visually reviewed no-hand frames**. Open Images `Confidence=0` rows from the
human verification sources `verification` / `crowdsource-verification` are
used only to discover *label-negative candidates*. They are not proof that no
hand is visible: a review of the initial eight-frame smoke found a visible
thumb in one image that Open Images had marked confidence=0. This real example
invalidated the earlier assumption that image-level negative labels were
sufficient for detector FPR evaluation.

The candidate generator still excludes confidence=1 or conflicting hand labels,
any Human hand bounding box, overlap with the positive hand-ROI manifest,
unsupported licences, non-validation metadata, non-zero rotation, and missing
attribution. It retains source URLs, licenses, metadata hashes, label CSV row
references and per-frame SHA-256 values. This establishes traceability, not an
upstream digital signature and not a pixel-level no-hand guarantee.

### Independent negative review samples

When preparing a new negative candidate batch after a prior review, pass
`--exclude-review-json` with that completed review JSON. The generator validates
the sidecar and excludes **every** prior source image ID (regardless of its
previous decision) before deterministic sampling. The prior review file SHA-256
is stored in the new candidate manifest input hashes, and the exclusion count is
reported. The manual workflow currently excludes the full Seed A review JSON, so
a replacement Seed B batch must have zero source-image overlap with Seed A. The
workflow fails closed if fewer than the configured minimum number of fresh
candidates remain.

### Required two-stage manual review

1. Run the manual workflow with `run_palm=true`,
   `prepare_negative_candidates_only=true`, and `run_rtmpose=false`.
   Keep the intended candidate maximum, minimum and seed. This prepares
   label-negative candidate PNGs, a pending review template, and paged contact
   sheets; it does **not** run Palm PTQ or report an FPR.
**Hand-vs-arm decision rubric (important):** classify whether a human *hand* is visible, not whether any arm-like body part is present.

- Choose `hand_visible` when a palm, the back of a hand, fingers, or a recognizable fragment of a hand is visible, even if cropped or partly occluded.
- Choose `no_hand_visible` when only an upper arm, forearm, or wrist is visible and there is no visible palm, fingers, or hand shape. An arm by itself is not a hand.
- Choose `uncertain` when blur, occlusion, cropping, or perspective makes it genuinely unclear whether the visible fragment is a hand. Do not guess.

2. Open the generated `openimages_negative_palm_review.html` in a local browser.
   It is a self-contained offline page: the PNG bytes are embedded, so it does
   not need network access or the original image host. Inspect every image at
   full size and choose exactly one decision per frame:
   `no_hand_visible`, `hand_visible`, or `uncertain`. Do not approve a
   visible hand, an ambiguous/occluded frame, or an image that cannot be
   confidently checked. Enter the actual reviewer identity, confirm that you
   inspected every image, and export the completed
   `openimages_negative_palm_frames_review.json`. Commit that JSON to the
   repository, for example under `tools/rtmpose-int8/reviews/`. The page does
   not make or suggest decisions; all labels are selected by the human reviewer.
3. Rerun with `prepare_negative_candidates_only=false` and set
   `negative_visual_review_path` to that repository-relative file. Keep the
   candidate maximum, minimum, and seed identical to stage one. The review
   sidecar is bound to the exact candidate-manifest SHA-256 and every frame's
   filename/SHA-256; a changed sample or image invalidates the review. The workflow
rebuilds the candidate set in the PTQ run and rejects it if the resulting manifest
or images differ from the reviewed artifact.

Only `no_hand_visible` decisions enter Palm FPR evaluation. `hand_visible`
and `uncertain` frames are explicitly excluded. The review must contain exactly
one decision for every candidate, have a non-empty reviewer, a UTC timestamp,
and the expected method/schema. At least the configured minimum number of
approved no-hand frames must remain (the manual workflow default is 128).
The review page requires a reviewer identity, an explicit “I inspected every
image” confirmation, a decision for every frame, and at least one approved
no-hand image before it enables JSON export. The page itself is only a local
data-entry aid; the review record is still an auditable human attestation, not
cryptographic proof that a reviewer actually inspected the pixels.

Before the quantizer environment/model is downloaded, the manual workflow verifies
the extracted artifact layout, exact PNG inventory, all image SHA-256 values,
contact-sheet presence, the offline review page's embedded image bytes, and the
pending template's manifest/frame hash bindings.
The evaluator then independently verifies the candidate manifest and all PNG
hashes before applying the completed review. Sampling is limited to the approved,
manifest-listed files;
missing reviews, pending templates, duplicate/unknown IDs, stale manifest hashes,
changed frame hashes, invalid decisions, and incomplete coverage fail closed.
The report records reviewer, timestamp, review SHA-256, manifest SHA-256, and
counts for approved, visible-hand and uncertain frames.

The negative images use the same whole-frame 256x256 RGB letterbox transform as
the positive Palm validation frames. The positive decision threshold defaults to
0.95, matching the app threshold; it remains configurable for diagnostics.
The evaluator reports FP32 and INT8 false-positive frame rates and a threshold
sweep separately from positive parity metrics, with a two-sided 95% Wilson
interval. The negative-FPR result remains diagnostic-only until the project
defines and validates an acceptance threshold. Even a human-reviewed sample is
a bounded screening set, not a high-confidence detector certification.

### Score-logit calibration invariant

The final detector score is a logit consumed by sigmoid. The output is intentionally
saturated outside the configured interval (currently `[-16, +16])), so every final
score-head branch must reserve the **whole symmetric interval**. Some parallel head
branches can contain only negative scores in a finite calibration sample. Intersecting
their observed min/max with `[-16, +16]` is incorrect: an interval such as `[-193, -20]`
would become the invalid range `[-16, -20]`. The PTQ tool now replaces every calibrated
score-chain range with the explicit symmetric interval and fails closed on missing,
non-finite, inverted, or shape-mismatched calibration entries.

After export, a separate quantization gate checks the actual score output tensor:
INT8/UINT8 dtype, representability of both ends of the configured logit interval (within
half an LSB), and an 8-bit quantization step budget derived from 255 available intervals.
This catches an asymmetric or excessively coarse output tensor before the FP32 parity
gate is considered. It does not weaken the existing parity thresholds or change the
detector's runtime threshold.

The positive parity gate checks same-anchor retention, score drift, box-center drift,
box-size drift, and the seven detector-associated keypoint coordinates in the 18-value
Palm output. Size and keypoint drift previously appeared in reports but were not part of
the PASS decision; they now have explicit mean/P95 regression budgets (2/6 raw output
units, matching the provisional center-drift budget). These are engineering safeguards
in approximate model-output units, not decoded-pixel accuracy thresholds or approved
runtime limits. The seven points are Palm-detector outputs, not the RTMPose 21-landmark
hand skeleton.

The positive gate also rejects non-finite FP32/INT8 score and box outputs, missing or
non-finite aggregate measurements, and malformed/NaN/infinite/negative custom gate
thresholds. Affine quantization metadata must use an integer zero-point within the
tensor dtype range; values are not silently truncated to integers. These are fail-closed
input-integrity checks, not a model-quality pass. The negative evaluation remains
diagnostic-only: no FPR acceptance threshold has yet been approved. A passing PTQ/parity
candidate is still **not runtime eligible**: strict QNN DSP delegation and physical-device
validation are separate gates.

### Palm gate criterion (changed 2026-12-07)

The first full-data palm run (seed 20261205) showed that per-anchor retention counts redundant
overlapping anchors near the threshold (93.5% retention while a hand was still found in 98.7% of
frames). The gate is now **frame-level recall at the app threshold (>= 95%)** plus the drift limits;
same-anchor retention stays in the report. This criterion was chosen after seeing that run, so it
must be confirmed on an independent seed (new candidates and a new human review).

No-hand false positives remain **report only**: the report adds a paired comparison on the same
frames (both / FP32-only / INT8-only / neither and an exact one-sided sign test). A limit on the
INT8 minus FP32 rate can be set with `--max-fpr-increase-pp` (workflow input
`negative_max_fpr_increase_pp`); no value is chosen by the tooling. Logit-error diagnostics compare
both logits after clamping to the score clip, because the INT8 output chain saturates there.

## PT2E exporter prototype

A first executable exporter now exists at
[`export_rtmpose_hand_int8.py`](export_rtmpose_hand_int8.py). It loads the
official RTMPose-M Hand checkpoint (Hand5-trained), reproduces the published LiteRT-Hand SafeRMSNorm and
GAU broadcast-reduce graph rewrites, applies PT2E static quantization, exports
a candidate, inspects actual LiteRT input/output metadata, and measures decoded
21-joint parity against PyTorch. An optional FP16 reference adds a second parity
comparison.

Run it in a Linux Python 3.11 environment with mutually compatible PyTorch and
TorchAO versions, plus `Pillow`, `litert-torch`, `ai-edge-litert`, `torchao`,
`mmengine`, `mmcv-lite`, `mmpose`, `Pillow`, and the MMPose optional
dependencies `munkres` and `json_tricks`. Install the exact RTMPose-M Hand config
through MMPose/MIM and download the pinned checkpoint from `SOURCE_MODEL.md`.

Example (the two image directories must contain already-cropped square hand
ROIs; do not put the same images in either directory or across splits):

```bash
python tools/rtmpose-int8/export_rtmpose_hand_int8.py \
  --config weights/rtmpose-m_8xb256-210e_hand5-256x256.py \
  --checkpoint weights/rtmpose-m_simcc-hand5_pt-aic-coco_210e-256x256-74fb594_20230320.pth \
  --calibration-dir data/hand5-calibration-crops \
  --validation-dir data/hand5-heldout-crops \
  --fp16-reference rtmpose-hand-fp16.tflite \
  --output build/rtmpose-hand-int8.tflite
```

Before sampling, the exporter decodes and audits every image in both folders,
rejects corrupt/non-square/tiny images and duplicate content, and checks for
cross-split leakage across the complete directories (not just the sampled
prefix). It then chooses a deterministic random subset without replacement;
the seed and selected per-file SHA-256 manifest are recorded in the report.
Use `--seed` to reproduce a particular calibration/validation sample.

The script writes a JSON report beside the model by default. Exit code 0
requires both the public INT8 I/O tensor contract and decoded-keypoint parity
against the PyTorch source (and against the optional FP16 reference when
provided). The report status is `INT8_IO_FULL_INTEGER_GRAPH_AND_REFERENCE_PARITY_PASS`;
the exporter fails closed if it cannot inspect operator details or finds
floating-point compute operators. Quantize/Dequantize boundaries are allowed,
but QNN HTP/DSP compatibility still requires physical-device testing. Exit code 2 means the candidate was exported but failed a contract
or parity gate; exit code 3 means conversion or inference failed.

Default reference-parity gates are mean decoded-joint drift <= 2 px, global
P95 drift <= 4 px, at least 95% of decoded joints within 4 px, per-crop
mean/P95 drift <= 4/8 px, and no single joint drifting by more than 12 px.
The per-crop and single-joint limits prevent a badly degraded hand or one
catastrophic landmark from disappearing inside a global validation average.
These are configurable with `--max-mean-error-px`, `--max-p95-error-px`,
`--min-within-4px-percent`, and `--max-joint-error-px`. They are engineering regression thresholds, not
ground-truth accuracy claims: parity only measures agreement with the source
model. A passing candidate still needs labeled accuracy review and strict QNN
HTP and DSP device tests before runtime integration.


## Ground-truth 21-landmark accuracy evaluator

Reference parity and actual landmark accuracy are different measurements.
Open Images V7 provides hand bounding boxes only, so it is appropriate for
realistic calibration and FP32-vs-INT8 parity, not a 21-point accuracy claim.

For a separate licensed/authorized 21-landmark validation set, prepare exact
256x256 hand crops and transform every annotation into that same crop pixel
space using the pinned Hand5 inference transform. The manifest schema is:

```json
{
  "schema_version": 1,
  "dataset": {
    "name": "Dataset name",
    "license": "Exact license identifier or URL",
    "source_url": "https://dataset.example",
    "attribution": "Required dataset/creator attribution"
  },
  "split": "validation",
  "coordinate_space": "crop_256_pixels",
  "keypoint_names": ["wrist", "thumb1", "thumb2", "thumb3", "thumb4", "forefinger1", "forefinger2", "forefinger3", "forefinger4", "middle_finger1", "middle_finger2", "middle_finger3", "middle_finger4", "ring_finger1", "ring_finger2", "ring_finger3", "ring_finger4", "pinky_finger1", "pinky_finger2", "pinky_finger3", "pinky_finger4"],
  "samples": [
    {
      "image": "hand-0001.png",
      "image_sha256": "0000000000000000000000000000000000000000000000000000000000000000",
      "keypoints": [[12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2], [12.0, 34.0, 2]]
    }
  ]
}
```

The `keypoint_names` array must contain all 21 names in the exact MMPose
Hand5 order. Each sample must contain 21 `[x, y, visibility]` triples;
visibility 0 is ignored, while 1 and 2 are scored. Images must be 256x256,
paths must remain inside the image directory, and SHA-256 hashes are verified.
The evaluator reports errors and PCK both overall and split by landmark visibility:
visibility 1 (labelled but occluded) and visibility 2 (visible). This matters because
a model can look deceptively good if occluded joints are mixed into a single
aggregate without showing their separate failure rate. Missing visibility groups
and unlabelled individual joints are emitted as NO_LABELS, never as zero error.
The evaluator still does not declare runtime eligibility or imply an acceptance
threshold. Synthetic smoke metrics remain meaningless.

The evaluator rejects missing license/attribution metadata, duplicate images,
wrong keypoint order, path traversal and malformed coordinates.

Run the LiteRT CPU measurement after generating an actual integer candidate:

```bash
python tools/rtmpose-int8/evaluate_landmark_accuracy.py \
  --model build/rtmpose-hand-int8.tflite \
  --images-dir data/hand-landmarks/validation \
  --manifest data/hand-landmarks/validation.json \
  --report build/rtmpose-landmark-accuracy.json
```

The report includes mean/median/P95/max pixel error and PCK@2/@4/@8. It does
not invent an acceptance threshold, certify the dataset license, prove DSP/HTP
placement, or declare runtime eligibility. This evaluator expects pre-cropped
images and labels in the same 256x256 coordinate frame; raw-image annotations
must first be transformed with the model's exact crop geometry.


The exporter-smoke workflow also invokes this evaluator against the generated
INT8 model using a manifest marked `smoke_only: true`. That verifies the real
LiteRT interpreter path and report generation only. The generated landmark
coordinates are arbitrary dummy labels; the workflow marks the report
`SMOKE_EVALUATOR_PLUMBING_ONLY`, and its error/PCK metrics have no accuracy
meaning.


## COCO-WholeBody 21-point hand validation import

COCO-WholeBody provides left/right hand boxes and 21 2D keypoints per valid
hand. Its upstream repository states that the dataset is for research and
non-commercial use only; it identifies the annotations as CC BY 4.0, while
the source images remain separately licensed by their owners. Commercial use
of annotations requires permission from the listed rights holder. See the
[official terms](https://github.com/jin-s13/COCO-WholeBody#terms-of-use) and
the [annotation format](https://github.com/jin-s13/COCO-WholeBody/blob/master/data_format.md).

No images or annotations are downloaded automatically or stored in this
repository. After obtaining the dataset independently and confirming that its
terms fit the intended use, prepare local validation crops:

```bash
python tools/rtmpose-int8/prepare_coco_wholebody_hand_validation.py \
  --annotations data/coco_wholebody_val_v1.0.json \
  --images-dir data/coco/val2017 \
  --output-dir data/hand-landmarks/coco-wholebody-validation \
  --split validation \
  --max-samples 1024 \
  --allow-research-noncommercial
```

The importer refuses to run without the explicit non-commercial acknowledgement,
requires an image-level license URL/name and source URL for every retained image,
skips invalid/unlicensed/missing samples, checks source image dimensions and safe
paths, and stores each image's source/license provenance in the manifest and
evaluator report. The generated images are local derivatives and must retain
their source-image terms. They must not be uploaded into this public repository.

Evaluate an existing INT8 candidate:

```bash
python tools/rtmpose-int8/evaluate_landmark_accuracy.py \
  --model build/rtmpose-hand-int8-litert-ptq.tflite \
  --images-dir data/hand-landmarks/coco-wholebody-validation \
  --manifest data/hand-landmarks/coco-wholebody-validation/landmark_ground_truth_manifest.json \
  --report build/rtmpose-coco-wholebody-landmark-accuracy.json
```

This is a non-commercial research benchmark path, not a blanket license grant
for NextVRera or its model. It does not retrain the checkpoint. COCO-WholeBody
is primarily a whole-body dataset rather than a purpose-built hand-only
close-up benchmark, so report sample count and visible-joint coverage and
treat the result as one external-domain evaluation, not proof of camera
tracking quality.


**Strict label typing:** COCO visibility values must be JSON integers `0`, `1`, or `2`; integral-looking floats such as `1.0` are rejected. Boolean coordinates are rejected rather than silently converted to numeric values.


## COCO-WholeBody label and crop integrity

The hand-crop importer preserves upstream COCO visibility classes exactly:
JSON integer `0` is unlabelled, `1` is labelled-but-occluded, and `2` is
visible. It rejects booleans, fractional values, and integral-looking floats
instead of converting arbitrary positive values into labels. Image dimensions
must also be JSON integers; malformed metadata is counted as a rejected
candidate rather than silently truncated. The crop-coordinate transform uses
the same square ROI origin and PIL half-pixel resize mapping as the crop writer.
Regression coverage lives in
[`test_prepare_coco_wholebody_hand_validation.py`](test_prepare_coco_wholebody_hand_validation.py), including a real PIL crop at image edges to verify gray padding and deterministic bounded sampling.


## Android crop parity (2026-12-05)

The COCO-WholeBody hand validation importer now uses the same bounded square
ROI geometry as Android `RtmposeLiteRtHandLandmarkEstimator`: side =
`ceil(max(box_width, box_height) * cropPaddingFactor)`, bounded by the
minimum source dimension and the configured 64 px minimum; origin uses
Kotlin-compatible truncation toward zero followed by frame-bound clamping.
The default context scale is 1.6, matching the Android adapter. In particular,
a hand box touching an image edge is clamped to the image rather than padded
with gray pixels. This makes labelled validation crops geometrically
comparable to the current camera path. The original padded crop helper remains
available for dataset workflows that explicitly require padding.


## VERA-Hand held-out 2D landmark evaluation (2026-12-07)

VERA-Hand provides manually verified 21-point MediaPipe-order 2D hand landmarks,
left/right labels, and explicit empty frames for a 52-video held-out IPN Hand
test split. Its data license is CC BY 4.0. The official image archive and
annotation JSON are separate downloads; this repository does not redistribute
the source images.

Prepare the local image archive and annotations before running the importer:

\`\`\`bash
python tools/rtmpose-int8/prepare_vera_hand_validation.py \\
  --annotations data/vera-hand/vera_hand_gt.json \\
  --images-dir data/vera-hand/images \\
  --output-dir build/vera-hand-test
\`\`\`

The importer enforces the official test inventory by default: 52 unique videos,
10,768 source frames, 10,690 hand annotations, and 261 empty frames. These
counts are configurable only for synthetic tests or a separately documented
source revision. It also enforces 640x480 source frames, plain frame
filenames, finite 21-point annotations, valid left/right flags, per-image
SHA-256 provenance, and non-overwriting output. It writes the usual
\`landmark_ground_truth_manifest.json\` plus \`vera_hand_empty_frames.json\`.
A bounded smoke subset can be produced with \`--max-samples N\`; it is marked
\`smoke_only\` and must not be used as an accuracy result.

The importer requires a minimum 90% retention of annotated hand instances by
default (`--min-retention-rate 0.90`). It fails closed and removes partial
outputs when too many annotated hands cannot be converted into a valid crop.
Repeated source frames with identical pixel content are **preserved** as
separate test observations; their crop hashes may match, but their output paths
and provenance remain unique by source frame. The manifest's
`allow_duplicate_image_content` flag is accepted only for the VERA-Hand TEST
split and does not relax duplicate-image protection for other datasets.
The manifest also records the exact annotation JSON SHA-256, its upstream URL,
and the sorted source-video ID inventory so the held-out split can be audited
and reproduced independently of the local image archive.


Important evaluation limits:
- The source does not publish hand detector boxes. ROIs are derived from the
  envelope of the verified landmarks, then cropped with the Android-compatible
  bounded 1.6 context geometry. The resulting score is conditional on a
  keypoint-derived oracle crop; it does not measure palm-detector recall,
  bounding-box accuracy, false positives, or end-to-end tracking.
- VERA-Hand has no per-keypoint visible/occluded categories. Its manifest sets
  \`visibility_semantics=unstratified_annotated_points\`; all annotated points
  contribute to overall errors/PCK, and the visibility breakdown is explicitly
  \`NOT_AVAILABLE\`. The importer rejects guessed occlusion state.
- The importer resolves the VERA hand scale from the source-frame distance
  between wrist landmark 0 and middle MCP landmark 9. If either is missing, it
  uses the mean for the same source video and hand side, then the global mean
  for that side. The evaluator maps crop errors back to source-frame pixels and
  reports normalized MPJPE plus micro PCK@0.02/0.05/0.10 over labelled joints.
  Samples without a resolvable scale are counted and excluded from normalized
  metrics. This is VERA-style scale normalization on oracle crops, not the
  full official detection/localization benchmark score.
- The 261 empty/no-hand frames are retained in a separate sidecar for a future
  detector-only evaluation. They are not mixed into pose-crop landmark scores.
- This is a held-out TEST set. Never use VERA-Hand frames for training,
  calibration, hyperparameter selection, or threshold tuning. The IPN Hand
  training split is separate and requires its own license/provenance checks.
- No QNN DSP placement, Android performance, or runtime eligibility is implied.

Source: [VERA-Hand project](https://gibranbenitez.github.io/VERA_Hand/),
[official annotations/repository](https://github.com/GibranBenitez/VERA-Hand),
[official data folder](https://drive.google.com/drive/folders/1JphSAR9u4K0ZWUHfGbAC8JIoPuw7jIKF),
[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
