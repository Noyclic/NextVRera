# RTMPose-Hand INT8 validation gate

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

A pass is only a tensor-contract pass. Float tensors, unsupported operators,
accuracy drift and backend partitioning still require separate evidence.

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

Use the MMPose Hand5 pose checkpoint and config, not the existing FP16 TFLite
file, as the quantization source:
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
the Hand5 SimCC graph and preprocessing. A candidate ONNX-to-TensorFlow/TFLite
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
Hand5 checkpoint. Then apply PT2E static calibration and inspect the resulting
artifact. A PT2E conversion succeeding does not guarantee INT8 external I/O or
QNN compatibility; the artifact must pass this repository's validator and
held-out parity tests before it is called an INT8 candidate.

See [QUANTIZATION_PLAN.md](QUANTIZATION_PLAN.md) for the updated route and
[Google LiteRT Torch PT2E API](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md).
