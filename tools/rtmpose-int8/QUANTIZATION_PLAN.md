# RTMPose-Hand INT8 quantization workflow

## Why the FP16 TFLite file is not the quantization source

The current LiteRT community artifact is a 28 MB FP16 conversion. It documents
a 256x256 NCHW RGB input and two float SimCC outputs `[1,21,512]`. It is useful
as an Android GPU baseline, but converting that file again is not the preferred
way to create the INT8 candidate. Start from the original MMPose Hand5 checkpoint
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

The upstream model is a MMPose/PyTorch checkpoint with RTMPose-specific modules.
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
