# RTMPose-M Hand INT8 quantization workflow

## Why the FP16 TFLite file is not the quantization source

The current LiteRT community artifact is a 28 MB FP16 conversion. It documents
a 256x256 NCHW RGB input and two float SimCC outputs `[1,21,512]`. It is useful
as an Android GPU baseline, but converting that file again is not the preferred
way to create the INT8 candidate. Start from the original MMPose RTMPose-M Hand checkpoint (trained on Hand5)
and its exact config (see `SOURCE_MODEL.md`).

## Conversion stages

1. Reproduce the upstream PyTorch inference path and preprocessing.
2. Export a float graph that retains the two SimCC outputs and compare it with
   the PyTorch checkpoint on a fixed validation crop set.
3. Convert/quantize using a converter that supports this graph's operations.
   Use representative RGB crops generated with the production 256x256 crop and
   normalization. Prefer full integer quantization; document any float islands.
4. Run `validate_model.py` on the artifact. A pass validates only public
   tensor I/O metadata, not internal operator types or numerical quality.
5. Run held-out parity against the PyTorch and FP16 references.
6. Inspect operator coverage for the target runtime. Probe QNN HTP and QNN DSP
   separately and fail closed if the requested backend cannot compile the full
   graph. Record unsupported/fallback partitions rather than calling a partial
   delegate run "DSP".
7. Only then add the Android INT8 engine. Its input/output quantization scales
   and zero points must be read from the actual model metadata, never copied
   from a different export.

## Why this repository does not yet contain a one-command converter

The upstream RTMPose-M Hand model is an MMPose/PyTorch checkpoint with RTMPose-specific modules.
A generic TFLite post-training quantizer cannot ingest that checkpoint directly,
and the existing FP16 LiteRT file does not include the PyTorch source graph.
The exact export path must first be reproduced and numerically validated. This
repo does not currently pin a tested MMPose + PyTorch + exporter + converter
environment or a licensed representative calibration set. Adding a script that
pretends otherwise would produce an unrepeatable or misleading artifact.

## Runtime integration guard

Do not change `RtmposeLiteRtRunner` to call itself INT8. It is the existing
FP16 GPU baseline. An INT8 runner must:
- inspect input and output tensor metadata at load time;
- quantize/dequantize with each tensor's own scale and zero point;
- preserve SimCC X/Y order and shapes;
- keep a strict backend selection with no silent CPU fallback;
- expose a separate provider identifier and diagnostics;
- leave MediaPipe and the FP16 runner intact.

## Preferred exporter investigation (2026-11-29)

A stronger candidate than the generic MMDeploy route has now been identified:
Google's `litert-torch` PyTorch converter. The existing public FP16
RTMPose-Hand LiteRT reference describes a direct PyTorch-to-LiteRT build using
the official MMPose family, with two model-specific graph rewrites:
- `ScaleNorm` is rewritten as SafeRMSNorm (scale by 1/64 before sum-of-squares)
  to avoid FP16 overflow in the norm reduction.
- RTMCC/GAU activation-by-activation BMM is rewritten as broadcast multiply +
  reduce-sum, preserving the mathematical operation while avoiding a known
  delegate issue.

The reference implementation is maintained in `john-rocky/LiteRT-Models` and is MIT-licensed; its exact hand conversion script is pinned in the exporter source header and its license notice is preserved in `third_party/licenses/LiteRT-Models-MIT.txt`. Its published conversion script creates FP32 and FP16 artifacts; it does not itself implement the PT2E INT8 path added here.

The RTMPose-M Hand model has no neck/PixelShuffle path. The reference reports
`[1,3,256,256]` input and ordered `simcc_x` / `simcc_y` outputs
`[1,21,512]`, and documents high PyTorch/LiteRT parity on its tested devices.
Those numbers are reference-device results, not Redmi/Snapdragon 685 results.

The first PT2E experiment used LiteRT-Torch's `PT2EQuantizer` with
`is_dynamic=False`. On the pinned RTMPose-M Hand graph it exported a TFLite
artifact, but the interpreter audit found 154 float-connected compute
operators out of 400, and the RTMCC `ScaleNorm` denominator at DIV node 363
collapsed entirely to its quantized zero-point. The mode warning was fixed,
but this experiment is not a usable full-integer route. Keep its code for
comparison; do not make it the default exporter smoke.

A separate Google AI Edge post-export quantizer is now being evaluated:
`litert-quantizer==0.11.0` with `static_wi8_ai8`. It accepts an unquantized
FP32 LiteRT FlatBuffer, collects activation statistics from representative
inputs, then transforms weights and activations to integer tensors. The
official toolkit documents support for operations including DIV, LOGISTIC,
MUL, SQRT and RSQRT, so it is a better candidate for the RTMCC/ScaleNorm graph.
The current CI route therefore exports an FP32 LiteRT baseline first and
quantizes it in a separate pinned Python environment. Its smoke run uses only
synthetic crops and can never be runtime-eligible. The toolkit is Alpha-stage;
its successful package installation/API, operator coverage, CPU invocation,
and parity all still need independent confirmation before considering a real
hand-crop evaluation, QNN placement or phone deployment.


### Real crop preparation (separate from smoke)

The synthetic CI crops only validate exporter plumbing. For actual calibration,
use real Open Images V7 Human-hand ROIs and keep calibration/validation source IDs
disjoint. The official Open Images download page links the box annotations,
class-description CSV, image metadata and official downloader.py.

First create an ID list from the train split for calibration:
    python tools/rtmpose-int8/prepare_openimages_hand_rois.py \
      --split train \
      --boxes-csv data/openimages/oidv6-train-annotations-bbox.csv \
      --class-descriptions-csv data/openimages/oidv7-class-descriptions-boxable.csv \
      --image-metadata-csv data/openimages/train-images-boxable-with-rotation.csv \
      --image-list-output build/openimages-train-hand-images.txt \
      --image-list-only --max-samples 512 --min-samples 128

Download those IDs with the official Open Images downloader.py, then run the
same command again with --images-dir pointing to the downloaded folder and
--output-dir build/rtmpose-calibration.

Repeat with the validation annotations and validation image-metadata CSV to
make the independent held-out set. The importer resolves the Human hand class
MID by display name, defaults to the Open Images CC BY 2.0 license URI (also
accepting the CC BY 2.0 text alias), excludes nonzero rotations
and occluded/truncated/group/depiction boxes, requires creator/title/source
attribution, and writes source/crop SHA-256 plus source-image ID metadata.
Keep the manifest alongside the generated crops. PTQ rejects overlapping
source ImageIDs when both manifests are present. The data path only calibrates
quantization ranges; it never trains or modifies the official checkpoint.

The default context scale is 1.25 to match the pinned MMPose v1.3.2
`GetBBoxCenterScale` validation pipeline used before `TopdownAffine`.
Open Images V7 supplies `Human hand` bounding boxes, not the model's 21 hand
landmark ground-truth coordinates. Its train/validation crops are therefore
suitable for representative calibration and held-out FP32-vs-INT8 parity only;
they must not be described as measured keypoint accuracy. For a true landmark
accuracy benchmark, use a separately licensed/authorized 21-point dataset and
report its ground-truth metrics independently. Candidate datasets such as
COCO-WholeBody and FreiHAND carry research/non-commercial restrictions, so this
workflow does not automatically download them or assume they are permitted for
all project uses.

Open Images recommends independently verifying per-image license terms before
reuse or redistribution. Do not fetch OneHand10K automatically: its access and
non-commercial research terms require explicit eligibility and permission.

Reference material:
- [LiteRT Torch PyTorch converter and PT2E quantization](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md)
- [Existing RTMPose-Hand LiteRT reference model and preprocessing](https://huggingface.co/litert-community/RTMPose-Hand-LiteRT)
- [Reference conversion guide and SafeRMSNorm/GAU rewrites](https://github.com/john-rocky/LiteRT-Models/blob/main/docs/LITERT_CONVERSION_GUIDE.md)

Do not assume the published FP16 file can be converted directly to INT8 without
reconstructing the PyTorch module. The reference's graph rewrites and
preprocessing are part of the reproducible model definition.


### Ground-truth landmark accuracy (separate from PTQ parity)

Open Images validation measures agreement between the FP32 and INT8 outputs
on realistic, source-disjoint hand crops; its bounding boxes are not joint
labels. A true accuracy result requires a separate authorized 21-keypoint
validation dataset. The new `evaluate_landmark_accuracy.py` accepts a
schema-1 manifest with dataset name, exact license, source URL, attribution,
validation/test split, coordinate space `crop_256_pixels`, the canonical
MMPose Hand5 keypoint order, and per-image SHA-256 plus 21
`[x,y,visibility]` labels.

The evaluator accepts only already-prepared 256x256 square crops, requires the
ground-truth labels to be expressed in the exact same crop coordinate space,
checks paths/hashes/keypoint order/license metadata, runs the integer model
through the LiteRT CPU interpreter, and reports mean/median/P95/max pixel error
plus PCK@2/@4/@8. Visibility 0 is ignored; 1 and 2 are scored. It deliberately
does not invent an accuracy acceptance threshold or mark the model
runtime-eligible. CPU accuracy measurement does not establish QNN HTP/DSP
placement or sustained on-device performance.

Example:
```bash
python tools/rtmpose-int8/evaluate_landmark_accuracy.py \
  --model build/rtmpose-hand-int8.tflite \
  --images-dir data/hand-landmarks/validation \
  --manifest data/hand-landmarks/validation.json \
  --report build/rtmpose-landmark-accuracy.json
```


### COCO-WholeBody 21-point local validation adapter

A local-only importer is available for COCO-WholeBody V1.0. It uses the official
left/right hand box and 21-point labels, transforms points into the exact
256x256 crop pixel coordinates, and records the image's own license ID/name/URL
plus source URL in every sample. The evaluator requires and preserves this
provenance for COCO-WholeBody records.

The dataset maintainer's terms state research/non-commercial use only for the
dataset annotations, with image rights separately governed by the source
Flickr/COCO image terms. Therefore the importer requires
`--allow-research-noncommercial`, downloads nothing, stores no imagery in Git,
and must not be used where those restrictions do not fit. This does not grant
commercial rights to the hand annotations or individual images. Use an
independently authorized dataset for any commercial validation path.
