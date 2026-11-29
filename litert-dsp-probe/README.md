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

## QNN per-operation profiling

The strict DSP probe first checks the packaged `libQnnTFLiteDelegate.so` for the external-delegate factory/destructor and QNN profiling result/clear functions.

- When all required symbols are exported, it creates the QNN delegate through Qualcomm's TensorFlow Lite external-delegate interface with `backend_type=dsp`, the packaged `libQnnDsp.so`, the extracted Hexagon skeleton directory, and `profiling=2` (Per Op Profiling).
- It passes the resulting `TfLiteDelegate*` to the TensorFlow Lite Java `Delegate` interface, invokes the model, copies the profiling result buffer before clearing it, and closes the delegate through the matching external-delegate destructor.
- The profiling result is bounded to 32 MiB and stored app-privately with a SHA-256 digest. The probe clears the warm-up profile before measurement; use `--num_warmup 0` for that exported profile. If the clear fails, the report records that the viewer should skip one warm-up execution instead. The user-triggered ZIP includes recent raw profile files under `qnn-profiles/`.
- The report records whether profiling was enabled, whether the warm-up profile was cleared, whether a non-empty profile was returned, its size/hash, and a suggested `qtld-profile-viewer` command. Measured latency includes profiling overhead whenever Per Op Profiling is enabled; it is not directly comparable to an unprofiled run.
- If the required profiling symbols are absent, the probe retains the existing Java `QnnDelegate` DSP path. It does not switch to CPU or GPU, and operator placement remains `NOT_VERIFIED`.
- If external delegate creation fails for any other reason, the strict DSP run fails with the captured diagnostic rather than silently switching paths.

Qualcomm documents `profiling=2` as Per Op Profiling and exposes `TfLiteQnnDelegateGetProfilingResult()` / `TfLiteQnnDelegateClearProfilingResult()` in `QnnTFLiteDelegate.h`. The online API documentation may describe a newer QAIRT release than the 2.34.0 libraries bundled in this probe; runtime symbol checks are therefore mandatory and the device report remains the source of truth for the actual packaged library.

To decode an exported profile on a machine with the matching QAIRT tools installed:

```bash
qtld-profile-viewer --input_profile_data qnn-profiles/<profile-file.bin> --topK 20 --output profiling_output.txt --num_warmup 0
```

References:
- [Qualcomm QNN TFLite delegate API](https://docs.qualcomm.com/nav/home/api-rst_file_include_QNN_QnnTFLiteDelegate_h.html)
- [Qualcomm external delegate options](https://docs.qualcomm.com/nav/home/options.html?product=1601111740009302)
- [Qualcomm profiling tutorial and qtld-profile-viewer](https://docs.qualcomm.com/nav/home/tutorial_qtld_net_run.html?product=1601111740010412)

A non-empty profile is necessary evidence for analysis, but the raw binary must still be decoded and checked for actual DSP node execution before reporting operator placement as verified.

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
