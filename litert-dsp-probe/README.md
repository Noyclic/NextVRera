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

## Crash recovery

- Every diagnostic run writes an app-private, synchronously flushed journal under `noBackupFilesDir`.
- A previous report is archived before the next test session starts.
- The journal includes sequenced stage events, device ABI/SDK metadata, native library inventory, tensor signatures, latency statistics and complete catchable Java stack traces.
- On the next launch, the app queries Android `ApplicationExitInfo` for its own process history.
- Native crash records include status/signal, process, PSS/RSS, timestamp and the system description when available.
- On Android 12+ the system may provide a raw native tombstone protobuf for a native crash. The probe stores the raw bytes separately; it does not claim to decode them. OS trace data may be unavailable or rotated.

Reference: [Android ApplicationExitInfo](https://developer.android.com/reference/android/app/ApplicationExitInfo).

## Native library packaging and preflight

The isolated probe enables Android native-library extraction because the Qualcomm delegate is configured with the app's `nativeLibraryDir` as its DSP skeleton search directory. Before it constructs the delegate, the probe verifies:
- `libQnnDsp.so` is present and is an AArch64 ELF;
- `libQnnDspV66Skel.so` is present and is a Hexagon ELF.

If either file is missing or has the wrong ELF machine, the test stops with a readable preflight error instead of entering the native Interpreter constructor. CI also checks both payloads in the arm64 APK.

Passing this preflight does not prove that the phone's FastRPC loader accepts the skeleton or that the OEM firmware allows DSP execution. A device can still reject an otherwise correctly packaged v66 skeleton.

## Native library inventory

The probe inspects app-visible files in `nativeLibraryDir` and reads the ELF header class, endianness and machine ID. It distinguishes ARM, AArch64 and Hexagon identifiers but does not infer QNN compatibility from those fields.

An ARM64 host library is not a Hexagon DSP skeleton. Do not put an ELF32 Hexagon image into an ARM JNI directory or guess a QNN skeleton search path. Confirm exact QNN runtime/device compatibility and loader expectations before changing packaging.

## Diagnostic ZIP

The user-triggered ZIP includes the current report, device/environment summary, app-visible native library inventory, a manifest and up to 12 bounded raw native tombstone protobufs. Review the package before sharing: it may include build fingerprints, paths, native filenames and raw crash data.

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
