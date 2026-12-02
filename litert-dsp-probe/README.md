# NextVRera LiteRT DSP Probe

A separate diagnostic APK for the pinned Qualcomm MediaPipe hand-detection models.

## Scope

- Downloads `HandDetector.tflite` and `HandLandmarkDetector.tflite` only after an explicit button press.
- Verifies exact file size and SHA-256 before installation and before running.
- Uses TensorFlow Lite Interpreter 2.16.1 with QNN 2.34.0 `DSP_BACKEND`.
- Disables NNAPI and XNNPACK in the strict DSP path.
- Does not intentionally fall back to CPU/GPU.
- Reports tensor names, shapes, types, byte sizes, warm-up, sample count, min, median, p90, p95, max, mean and standard deviation.
- Provides a copyable report and user-triggered ZIP export.

## Separate reference control — not a fallback

The UI has a separate **CPU reference control · no delegate** action.

- It constructs a no-delegate TensorFlow Lite Interpreter.
- It disables NNAPI and XNNPACK.
- It runs the same pinned models with zero-filled inputs.
- It reports that result as `CPU_REFERENCE_CONTROL`, never as DSP.
- It is started only when the user explicitly taps its button.
- A strict QNN failure never launches the reference control automatically.

This control helps distinguish a model/TFLite parsing issue from a QNN-specific initialization or graph-preparation failure. It does not test detection quality and does not prove DSP compatibility.

## Android 12+ CDSP FastRPC visibility

The strict DSP path first attempts to load `libcdsprpc.so` in the app class-loader namespace. The isolated probe manifest requests this vendor library as optional using `<uses-native-library>`, so the APK remains installable when the OEM image does not expose CDSP FastRPC.

- If loading succeeds, the report records `qnn.fastrpc loadable=true` and the QNN test may continue.
- If loading fails, the probe stops before QNN delegate / Interpreter construction and records the linker error. It does not attempt a CPU/GPU fallback.
- Android's vendor public-library allowlist and OEM image policy still apply. The manifest declaration cannot expose a library that the device does not publish to third-party apps.

This check prevents a known FastRPC visibility failure from being mistaken for a model-graph failure. It does not prove that the DSP is operational or that operators are placed on it.

Reference: [AOSP native library namespaces](https://source.android.com/docs/core/permissions/namespaces_libraries).

## QNN delegate construction and profiling status

The strict DSP execution path uses Qualcomm's packaged Java `QnnDelegate` API directly:

- Configure `QnnDelegate.Options` with `DSP_BACKEND` and the verified app-private Hexagon skeleton directory.
- Add that delegate to the TensorFlow Lite `Interpreter.Options` and construct the Interpreter using the same Java integration pattern as the existing HTP Interpreter probe.
- NNAPI and XNNPACK remain disabled. There is no automatic GPU or CPU fallback.
- The active path does not construct a `TfLiteDelegate*` through the custom JNI external-delegate wrapper. That experimental wrapper remains in the source tree for ABI research, but it is not instantiated or passed to the Interpreter until its compatibility with the pinned TFLite/QNN binaries is independently verified.

Per-op profiling is intentionally disabled in this execution path. The probe still records the packaged Java API surface and native profiler-symbol inventory as read-only diagnostics, but it does not call profiler functions or claim that a profile was captured. This prioritizes a known Qualcomm Java delegate construction route over an unverified hand-built native delegate bridge.

A successful delegate constructor or Interpreter invocation is still not proof of DSP placement. Operator placement remains `NOT_VERIFIED` until a supported profile is captured, decoded and independently reviewed.

## Crash recovery

- Every diagnostic run writes an app-private, synchronously flushed journal under `noBackupFilesDir`.
- A previous report is archived before the next test session starts.
- The journal includes sequenced stage events, device ABI/SDK metadata, native library inventory, tensor signatures, latency statistics and complete catchable Java stack traces.
- On the next launch, the app queries Android `ApplicationExitInfo` for its own process history.
- Native crash records include status/signal, process, PSS/RSS, timestamp and the system description when available.
- On Android 12+ the system may provide a raw native tombstone protobuf for a native crash. The probe stores the raw bytes separately; it does not claim to decode them. OS trace data may be unavailable or rotated.

Reference: [Android ApplicationExitInfo](https://developer.android.com/reference/android/app/ApplicationExitInfo).

## Native library packaging and preflight

The ARM64 QNN host library and Hexagon DSP skeleton are handled as different payload types:
- `libQnnDsp.so` is checked in Android's `nativeLibraryDir` as an AArch64 ELF host library.
- Hexagon skeleton images (including `libQnnDspV66Skel.so`) are extracted directly from the APK's `lib/arm64-v8a/` entries into `noBackupFilesDir/qnn-dsp-skeletons/`.
- The extracted directory, not `nativeLibraryDir`, is passed to `QnnDelegate.Options.setSkelLibraryDir()`.
- Each extracted skeleton is checked as little-endian ELF32 / machine 164 (Hexagon) before the delegate is constructed.

This restores the directory handling used by the previously working Qualcomm DSP integration. Passing this preflight still does not prove that the phone's FastRPC loader accepts the skeleton, that the OEM firmware allows DSP execution, or that model operators are placed on DSP.

## Native library inventory

The probe inspects app-visible files in `nativeLibraryDir` and reads the ELF header class, endianness and machine ID. It distinguishes ARM, AArch64 and Hexagon identifiers but does not infer QNN compatibility from those fields.

An ARM64 host library is not a Hexagon DSP skeleton. Do not put an ELF32 Hexagon image into an ARM JNI directory or guess a QNN skeleton search path. Confirm exact QNN runtime/device compatibility and loader expectations before changing packaging.

## Diagnostic ZIP

The user-triggered ZIP includes the current report, device/environment summary, app-visible native library inventory, a manifest, up to 12 bounded raw native tombstone protobufs, and up to four recent bounded QNN profile files. Review the package before sharing: it may include build fingerprints, paths, native filenames and raw crash data.

## Important limits

The initial probe invokes each model with a zero-filled input tensor. A successful invocation proves model loading and delegate-backed invocation did not throw; it does **not** prove useful palm detection, correct preprocessing, ROI generation, landmark quality or two-hand tracking.

Operator placement remains `NOT_VERIFIED` until QNN instrumentation provides direct evidence. A successful delegate setup alone is not proof of full DSP placement.

No camera is opened. The probe does not alter MediaPipe, the main app or EndXR runtime state. It does not activate the standalone tracker.

## Device test

1. Build/install `litert-dsp-probe-debug.apk` on a supported Qualcomm device.
2. Tap **Download models** and wait for both SHA-256 checks.
3. Run **CPU reference control** as an explicitly separate diagnostic, when needed.
4. Run **Strict QNN DSP test** separately.
5. Copy the report or export the ZIP after any restart.
6. Compare the last durable stage with Android process-exit metadata.

A failure is a valid diagnostic result. Preserve evidence; do not silently retry with another backend.


## Known-good MobileNet DSP control

The existing strict DSP action now runs the same MobileNet V1 224 quantized model used by the earlier `feature/hardware-probe-apk` test before it checks the two hand models. The model is pinned to immutable Git revision `4207d29a88279998c4931ea33507dad9c62ecc63`, exact size `4,276,352` bytes and Git blob SHA-1 `437640b069407fc49dba3eb2c14753eb456567a9`.

The control uses the same deterministic byte pattern as the old hardware probe and runs 100 QNN DSP invocations. It is a runtime/backend control, not a hand-tracking model. The two currently pinned hand models remain FLOAT32 and are expected to be rejected before QNN delegate creation. The separate CPU reference action can run the same control model but is never used as an automatic fallback.
