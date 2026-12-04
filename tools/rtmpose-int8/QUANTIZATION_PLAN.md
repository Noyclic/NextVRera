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

Reference material:
- [LiteRT Torch PyTorch converter and PT2E quantization](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md)
- [Existing RTMPose-Hand LiteRT reference model and preprocessing](https://huggingface.co/litert-community/RTMPose-Hand-LiteRT)
- [Reference conversion guide and SafeRMSNorm/GAU rewrites](https://github.com/john-rocky/LiteRT-Models/blob/main/docs/LITERT_CONVERSION_GUIDE.md)

Do not assume the published FP16 file can be converted directly to INT8 without
reconstructing the PyTorch module. The reference's graph rewrites and
preprocessing are part of the reproducible model definition.
