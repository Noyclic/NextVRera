# RTMPose-M Hand exporter environment

The reproducible exporter prototype is tested in a separate, manually triggered
GitHub Actions workflow. It uses Linux x86_64 and CPython 3.11.

## Pinned stack

- PyTorch 2.10.0 CPU / torchvision 0.25.0 CPU
- TorchAO 0.17.0 (PT2E)
- LiteRT Torch 0.10.0
- ai-edge-litert 2.3.0
- MMPose 1.3.2, MMEngine 0.10.6, MMCV-Lite 2.1.0
- NumPy 1.26.4 and Pillow 11.1.0

The PT2E code follows the Google LiteRT Torch converter's documented static
quantization sequence: capture, prepare, representative calibration,
`convert_pt2e(..., fold_quantize=False)`, and `litert_torch.convert`.
The pinned PyTorch 2.10 environment uses the documented
`torch.export.export(...).module()` path. The selected capture API is recorded
in the export report. TorchAO 0.17.0's Python PT2E API supports PyTorch 2.10. MMEngine 0.10.6 includes the upstream fix for duplicate Adafactor registration introduced by newer PyTorch versions.
The dependency set is a candidate reproducible environment, not yet a claim
that every dependency combination is verified on the target Android device.
The official checkpoint is loaded with PyTorch's safe `weights_only=True`
loader and a narrow allowlist for NumPy metadata reconstruction; the exporter
does not disable safe loading or enable unrestricted pickle deserialization.

## Run the pipeline smoke test

Open GitHub Actions → **RTMPose-M Hand INT8 exporter smoke (manual)** →
**Run workflow**.

The workflow downloads the official MMPose v1.3.2 RTMPose-M Hand config and
Hand5 checkpoint, creates separate synthetic crop folders, then executes the
real checkpoint through PT2E and LiteRT conversion. This checks whether the
export stack can load the source model, quantize, emit a TFLite file, and
inspect its real I/O and operator graph.

**Important:** synthetic crops are only plumbing fixtures. They are not real
hand samples and are not representative calibration. The exporter marks any
result `SMOKE_ONLY_NOT_FOR_RUNTIME`; parity-gate errors are reported but do
not block this smoke workflow. Structural failures (non-INT8 I/O, wrong
SimCC shapes, or float/unsupported compute operators) still fail the run.
Never copy the smoke artifact into the app or use it for performance or
accuracy claims.

A production candidate still requires separate real crops from the runtime's
production ROI/crop/rotation pipeline, disjoint held-out crops, passing
PyTorch/FP16 parity, and strict QNN HTP and DSP device tests.

## Official sources

- [MMPose v1.3.2 RTMPose-M Hand config](https://github.com/open-mmlab/mmpose/blob/v1.3.2/configs/hand_2d_keypoint/rtmpose/hand5/rtmpose-m_8xb256-210e_hand5-256x256.py)
- [Official Hand5 RTMPose-M checkpoint](https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/rtmpose-m_simcc-hand5_pt-aic-coco_210e-256x256-74fb594_20230320.pth)
- [LiteRT Torch PT2E quantization guide](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md)
