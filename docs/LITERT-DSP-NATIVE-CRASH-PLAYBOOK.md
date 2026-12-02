# NextVRera — Qualcomm LiteRT DSP native-crash playbook

Status: diagnostic procedure for the isolated `:litert-dsp-probe` module. This document does not claim that the current crash root cause has been identified.

## 1. Current confirmed device failure

The Redmi Note 13 4G test of package `com.noyclic.literdsp` produced a native process crash:

- Signal: `SIGSEGV` (signal 11), null pointer dereference.
- Android exit classification: `REASON_CRASH_NATIVE` / reason 5, status 11.
- Crashing thread: `NextVRera-QNN-D`.
- Stack frames included `libQnnDsp.so`, `libQnnTFLiteDelegate.so`, `libtensorflowlite_jni.so`, and `NativeInterpreterWrapper_createInterpreter`.
- Last durable app breadcrumb: the Interpreter constructor was about to apply the delegate and prepare the model graph.

The evidence localizes the failure to the native QNN DSP / TFLite delegate path while the interpreter is being constructed. It does not identify which internal QNN component dereferenced the null pointer.

## 2. Facts versus hypotheses

### Confirmed

- The crash is native, not a Kotlin exception.
- The process died while the strict QNN DSP test was building the TFLite Interpreter/delegated graph.
- A Kotlin `try/catch` cannot recover from SIGSEGV or SIGABRT after the process is terminated.
- A requested QNN delegate or a loaded QNN library is not proof that all model operators ran on the DSP.
- The current strict probe must not silently switch to CPU, GPU or NNAPI.

### Not verified

- Whether the model graph itself is valid for this exact Interpreter/delegate combination.
- Whether QNN runtime and delegate are fully compatible with the selected TFLite build.
- Whether all required DSP skeleton images are packaged, discoverable and compatible.
- Whether the backend fails during QNN context/device setup, graph partitioning, compilation or another native stage.
- Whether any operator is placed on DSP. Until direct evidence exists, keep `operatorPlacement=NOT_VERIFIED`.

### Competing hypotheses (not diagnoses)

| Hypothesis | What would support it | What would weaken it |
| --- | --- | --- |
| TFLite model/parser problem | The no-delegate reference Interpreter also fails while loading the same pinned model | Reference construction and CPU-control invocation pass repeatedly |
| QNN delegate constructor problem | The crash moves to `QNN_DELEGATE_CONSTRUCTING` | Delegate construction returns repeatedly |
| Delegate registration problem | Crash occurs during `DELEGATE_REGISTERING` / `addDelegate` | Registration returns and crash is later |
| QNN graph preparation problem | Reference passes; QNN crashes at `INTERPRETER_CONSTRUCTING` | A later, reproducible stage is the first failing boundary |
| DSP skeleton discovery / ABI issue | Inventory or backend logs show wrong/missing skeleton class, machine, path or loader error | Runtime confirms the correct image was found and loaded |
| Version/API incompatibility | Exact AAR/runtime/TFLite manifests or vendor logs show an unsupported combination | Vendor-supported versions and matching ABI are independently confirmed |

## 3. Test sequence

Run these as separate explicit actions. The reference test is never an automatic fallback.

### A. Verify model integrity

1. Install the isolated probe APK.
2. Tap **Download models**.
3. Confirm both exact byte counts and SHA-256 values.
4. Do not copy model files from other branches or replace pinned artifacts during a diagnostic comparison.

Pinned detector:
- Name: `HandDetector.tflite`
- Size: 7,072,880 bytes
- SHA-256: `7fed965f73757224de6c7f9251781b924f242e753b1246c708525b015c6dc371`

Pinned landmark:
- Name: `HandLandmarkDetector.tflite`
- Size: 8,070,980 bytes
- SHA-256: `628856ec43b60e828c86d9ffac562f076484d1763242060e4cf16be08d36fb29`

Source revision: `5699e8b7740034d58235fe95ae61a1606ea448e2`.

### B. Run the separate reference control

1. Tap **CPU reference control · no delegate**.
2. The reference runner constructs a TensorFlow Lite Interpreter without QNN, NNAPI or XNNPACK.
3. It feeds zero-filled input tensors and records tensor metadata and invocation timings.
4. This action answers only whether the pinned model can be parsed and invoked through the no-delegate control path in this build.
5. It is not a detection-quality test and it is not evidence of DSP compatibility.

Interpretation:
- If the no-delegate control fails before invocation, investigate model integrity, TFLite parser/API use, tensor contracts and memory.
- If the no-delegate control succeeds but strict QNN fails, focus on QNN initialization/delegate/graph preparation. This narrows the search; it does not prove which QNN internal layer is faulty.

### C. Run strict QNN DSP independently

1. Tap **Run strict QNN DSP test**.
2. Confirm `backend=QNN DSP_BACKEND`, `NNAPI=false`, `XNNPACK=false`.
3. Check the last durable stage in the report after any crash.
4. Never interpret a CPU reference result as a strict DSP pass.
5. Never infer placement from a successful delegate constructor alone.

## 4. Native library inventory and ELF notes

### 2026-11-29 packaging finding and correction

The 2026-11-29 device report showed `FLAG_EXTRACT_NATIVE_LIBS` clear and zero files visible in the app's `nativeLibraryDir`. The strict runner nevertheless passed that directory to `QnnDelegate.Options.setSkelLibraryDir()`. This made the configured skeleton search directory unverified and potentially empty at runtime.

The isolated probe now explicitly enables Android native-library extraction and performs a preflight before constructing the delegate:
- `libQnnDsp.so` must be a readable AArch64 ELF in `nativeLibraryDir`;
- `libQnnDspV66Skel.so` must be a readable Hexagon ELF in the same directory;
- CI checks that both files are actually present in the arm64 APK.

This addresses a concrete packaging/search-path gap. It does **not** prove that Android's FastRPC loader accepts the skeleton, that the OEM firmware permits unsigned DSP images, or that the native SIGSEGV is resolved. If preflight passes but the process still crashes, inspect FastRPC/QNN logcat for skeleton load, signature verification, RPC initialization and backend errors.

Qualcomm's Android delegate integration example also configures the skeleton directory from `applicationInfo.nativeLibraryDir`; that path is only useful when the required payload is actually present and accessible. See [Google AI Edge Qualcomm delegate setup](https://developers.google.com/edge/litert/android/npu/qualcomm).

A separate Qualcomm AI Hub report documents v66 Android devices where the DSP skeleton file was found under the app's `lib/arm64` directory but FastRPC still rejected it during dynamic loading/signature verification. This is a known class of OEM/runtime restriction and cannot be fixed by changing the Java path alone. See [qualcomm/ai-hub-apps issue #46](https://github.com/qualcomm/ai-hub-apps/issues/46).


The probe records the app's `nativeLibraryDir`, matching native filenames, byte counts, and a small read-only ELF header summary.

ELF machine IDs used by the inspector:
- 40: ARM
- 183: AArch64
- 164: Hexagon
- 3: x86
- 62: x86_64

ELF32/Hexagon is a file-format clue, not proof that a particular skeleton matches the installed QNN runtime or device DSP. ARM64 host libraries and Hexagon DSP skeleton images are different payload classes and must not be put into the same ABI bucket blindly.

Important cautions:
- Do not package a Hexagon ELF32 skeleton as an ARM JNI library.
- Do not assume the app's ARM `nativeLibraryDir` is the correct DSP skeleton directory.
- Do not set or change a skeleton path based only on a plausible folder name.
- Verify the exact QNN runtime version, supported device/DSP target, skeleton filename, loader search path and vendor documentation before changing packaging.
- The current inventory inspects only the directory and filenames visible to the app. It does not scan all system partitions, does not load a skeleton, and does not prove QNN runtime discovery.

## 5. Android previous-process-exit recovery

On the next app launch, the probe queries `ActivityManager.getHistoricalProcessExitReasons` for its own package and imports new records into the private journal.

A native-exit record may include:
- process name and timestamp,
- Android reason code and signal status,
- PSS/RSS when available,
- system-provided description,
- path to a raw native tombstone protobuf when Android supplies one.

Beginning with Android 12 (API 31), `ApplicationExitInfo.getTraceInputStream()` can return a tombstone trace for a native crash. This is system-managed data and may be absent or overwritten by the circular trace buffer. The APK preserves the available bytes as a raw `.pb` file; it does not claim to decode the protobuf into a readable stack.

Reference: [Android ApplicationExitInfo API](https://developer.android.com/reference/android/app/ApplicationExitInfo).

## 6. Diagnostic ZIP content and privacy

The user-triggered ZIP export may include:
- last diagnostic journal,
- device/ABI/environment summary,
- app-visible native library inventory,
- up to 12 bounded raw native tombstone protobufs,
- an export manifest.

Review the bundle before sharing. It can contain device model/build fingerprints, package paths, timing, native library filenames, and raw native crash data. Do not upload logs automatically or share them publicly without reviewing their contents.

## 7. Expected stage interpretation

| Last recorded stage | What was about to happen |
| --- | --- |
| `MODEL_PREFLIGHT` / `MODEL_VERIFIED` | File validation and verified model preparation |
| `QNN_OPTIONS_PREPARING` | Build QNN delegate options |
| `QNN_DELEGATE_CONSTRUCTING` | Construct QNN delegate through its native boundary |
| `DELEGATE_REGISTERING` | Attach delegate to TFLite Interpreter options |
| `INTERPRETER_CONSTRUCTING` | Construct Interpreter and prepare delegated graph |
| `INTERPRETER_CREATED` | Interpreter returned; inspect tensor metadata |
| `WARMUP` | First zero-input invocation |
| `MEASUREMENT` | Repeated zero-input invocation samples |
| `MODEL_COMPLETE` | Invocation completed; placement is still not verified |

If the process died between a breadcrumb and its following completion event, treat that interval as the failing boundary, not as proof of the exact native function.

## 8. Acceptance criteria for this diagnostic phase

- The reference control and strict QNN path are visibly separate.
- A failure in one path does not launch the other.
- All model files are verified against pinned sizes and hashes.
- Every native boundary has a synchronously flushed stage breadcrumb.
- Previous process-exit metadata is imported on next launch when the OS exposes it.
- A native tombstone is stored raw and exported only after an explicit user action.
- Native library architecture inventory is informative but conservative.
- Latency is reported with sample count, min, median, p90, p95, max, mean and standard deviation.
- Strict DSP still reports `NOT_VERIFIED` for operator placement unless direct evidence is introduced.
- MediaPipe, the primary app, EndXR and camera policy remain untouched.

## 9. Next engineering work after CI

1. Run JVM tests for the stage machine, latency summaries, ELF parser and model pin contract.
2. Build the isolated APK with the Android CI workflow.
3. Install on the Redmi Note 13 and run the reference control once for each model.
4. Run strict QNN once, capture a fresh ZIP, and compare the last stage and Android exit record.
5. Only then change QNN packaging, skeleton selection or dependency versions based on new evidence.
6. Keep the main branch unchanged until review, CI and physical-device evidence are complete.


## 10. Qualcomm delegate profiler API discovery

Qualcomm's current TFLite delegate documentation describes a native profiling interface:
- `TfLiteQnnDelegateProfilingOptions` includes `kProfilingOff`, `kBasicProfiling`, `kPerOpProfiling`, and `kLintingProfiling`;
- `TfLiteQnnDelegateGetProfilingResult(delegate)` returns a byte buffer and length;
- `TfLiteQnnDelegateClearProfilingResult(delegate)` clears accumulated profiling output.

The detailed profiler format can include graph count, backend ID, RPC/accelerator execution times, and per-operation cycle counts. These are the kind of backend-side evidence needed to move beyond the current invocation-only verdict.

Important version boundary: the publicly retrieved profiler tutorial is the current Qualcomm documentation, not a byte-for-byte header extracted from the Maven 2.34.0 AAR. Do not copy its struct layout into a native bridge or assume the Java wrapper exposes the C API.

The probe therefore adds a read-only discovery step after QNN delegate construction:
1. list declared methods/fields for the exact Java `QnnDelegate` and `QnnDelegate.Options` classes in the installed artifact;
2. list the Java `org.tensorflow.lite.Delegate` handle interface and Interpreter options surface;
3. use `dlopen` / `dlsym` to check whether the packaged `libQnnTFLiteDelegate.so` exports the documented profiler C functions and whether the QNN backend libraries export profile API symbols.

This inspection does not call the profiling functions, mutate options, or dereference a delegate handle. It is intentionally non-invasive. The output will decide the next implementation route:
- If the Java wrapper exposes profiling configuration and delegate handle access, use only those documented methods and capture the returned native profile buffer.
- If it does not, obtain and verify the exact 2.34.0 header/ABI before implementing a native C-API delegate path. Do not guess struct offsets or reinterpret private Java fields.
- If profiler symbols are absent, do not report profiling as supported by this packaged build; investigate a compatible Qualcomm SDK/delegate package before continuing.

Reference: [Qualcomm TFLite delegate profiler tutorial](https://docs.qualcomm.com/nav/home/tutorial_qtld_profiler.html).


## 6. Findings from physical diagnostics ZIP #4 (2026-11-29)

The fourth Redmi Note 13 4G report adds native log evidence that was not present in the earlier summary:

- FastRPC preflight reports `libcdsprpc.so` loadable in the app class-loader namespace.
- The V66 skeleton is present as ELF32 / Hexagon, and FastRPC logs show successful `remote_handle64_open` calls for `libQnnDspV66Skel.so`.
- The same log stream also contains transient skeleton dynamic-load failures (`RX VA 0xFFF00000 outside ELF segment`) and QNN backend initialization failures, followed by a later successful skeleton open. Treat this as a failed attempt followed by recovery, not as proof that every initialization attempt failed or that the skeleton is fully compatible.
- QNN emits repeated `Input/Output has incorrect Datatype 0x232` messages during graph preparation. The numeric value is retained as an opaque vendor diagnostic code here; it is **not** mapped to a TFLite tensor type without a matching QAIRT 2.34.0 header or source definition.
- The report's two model log blocks contain overlapping/stale PID logcat history. The probe now starts logcat at the live tail for each model, writes model-specific blocks and summarizes datatype/backend/skeleton/partition observations independently.
- A model invocation that returns while native QNN errors are present or delegated-node coverage is absent is reported as `INCOMPLETE`, not a clean pass. This does not itself verify DSP placement.

### Follow-up evidence required

1. Re-run both models with the new APK and export the ZIP.
2. Compare each model's fresh `QNN_NATIVE_LOGCAT_<model>` block and its tensor snapshots.
3. If `0x232` remains, inspect the pinned model's FlatBuffer tensor/operator metadata and the exact QAIRT 2.34.0 datatype definitions before attempting any graph conversion.
4. Decode each profile with the matching `qtld-profile-viewer`. A 116-byte profile is not sufficient proof of useful per-op placement.
5. Keep MediaPipe as the primary tracker until both models pass cleanly and real-frame end-to-end tracking is measured.



## 7. Root cause evidence: FLOAT32 model tensors versus DSP UINT8 contract

The ZIP #4 report's detector tensor snapshots show:

- Input `image`: `FLOAT32`, shape `1x256x256x3`.
- Output `box_coords`: `FLOAT32`, shape `1x2944x18`.
- Output `box_scores`: `FLOAT32`, shape `1x2944x1`.

The QNN log's `0x0232` code maps to `FLOAT32` in the QNN datatype encoding. This is consistent with the repeated `incorrect Datatype 0x232` messages. Qualcomm's current acceleration-support page states that the QNN DSP backend supports quantized UINT8; its HTP documentation separately describes FLOAT32 models running with FLOAT16 math on selected SoCs. The pinned Qualcomm MediaPipe hand model repository describes the TFLite asset as the `float` precision export.

Therefore, the strongest current explanation is a model/backend precision mismatch, not a missing FastRPC library:
- FastRPC is loadable.
- The V66 skeleton can be opened by FastRPC, though one failed load attempt is also logged.
- The detector model exposes FLOAT32 input/output tensors.
- The DSP backend expects quantized UINT8 tensors.

The probe now performs a no-delegate metadata-only TFLite construction before QNN initialization. It refuses to pass known non-UINT8 I/O contracts into the DSP delegate and reports the exact tensor types. This does not inspect every internal tensor; even a UINT8 I/O model must still be checked for full-graph compatibility and actual delegated-node coverage.

**Next engineering step:** obtain or produce genuinely UINT8-quantized detector and landmark models, including representative calibration data and accuracy validation. Do not simply cast FLOAT32 buffers to UINT8; that would corrupt model semantics. MediaPipe remains untouched until the quantized pair passes model-quality and on-device DSP tests.

Sources:
- [Qualcomm AI Runtime acceleration support](https://docs.qualcomm.com/nav/home/support.html?product=924033590759186372) — DSP backend supports quantized UINT8.
- [Qualcomm MediaPipe-Hand-Detection model card](https://huggingface.co/qualcomm/MediaPipe-Hand-Detection) — lists TFLite float precision assets.
- [ONNX Runtime QNN datatype conversion table](https://github.com/microsoft/onnxruntime/blob/5e289356eff2c1c66e83696a7b119f388230d5af/onnxruntime/python/tools/qnn/add_trans_cast.py) — maps `0x0232` to FLOAT32.



## 8. CPU partitioning guard

Disabling NNAPI and XNNPACK does **not** disable TensorFlow Lite's built-in CPU kernels. When a delegate accepts only part of a graph, TFLite can execute the remaining partitions on CPU. Therefore:
- A QNN delegate constructor returning is not a DSP pass.
- A model invocation returning is not a DSP pass.
- A positive but partial `delegatedNodes/totalNodes` summary is not a DSP-only result.
- The probe reports `PASS` only when there are no parsed QNN datatype/backend/skeleton errors and the captured summary shows `delegatedNodes == totalNodes`.
- Missing coverage or partial coverage is `INCOMPLETE`; it is not silently described as DSP execution.

This is still a conservative log-based gate, not a decoded per-op profile. Keep `operatorPlacement=NOT_VERIFIED` until the profile itself is decoded and confirms the graph placement.

