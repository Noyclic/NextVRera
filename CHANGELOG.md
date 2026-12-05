# Changelog

## 2026-12-04

### EndGVR / strict package-local VrApi resolution
- Require both the OVRPlugin consumer and libvrapi.so companion to reside in the same recognized lib/<abi>/ directory before reporting RESOLVED_IN_APK.
- Do not treat a matching ELF machine in an assets/ or unknown archive path as a linker-visible package-local companion.
- Add regression tests for provider and consumer objects outside recognized ABI library directories; preserve the distinction between static link evidence and runtime behavior.


### XR Shell / emulator smoke screenshot coverage
- Save the real Mode Selector screen as `mode-selection.png` after the UI test confirms it is visible; satisfy the emulator artifact contract without weakening the navigation assertions.

### EndGVR / automated OpenSaberVR AAR linker audit
- Add a separate GitHub Actions workflow that pins the OpenSaberVR source commit, verifies AAR Git blob hashes and importer metadata, and parses the selected and disabled OVRPlugin AAR ELF contents with GNU readelf.
- Confirm the selected AndroidUniversal AAR has ARM64 and ARMv7 OVRPlugin/VrApi pairs; the ordinary Android AAR is disabled and contains only an ARMv7 pair.
- Confirm the selected `libOVRPlugin.so` exports 407 global/weak `ovrp_*` symbols and imports 52 undefined `vrapi_*` symbols; its same-ABI companion `libvrapi.so` exports 75 `vrapi_*` symbols.
- Confirm all 52 imports resolve with zero unresolved symbols on both ARM64 and ARMv7. Keep this as source-AAR static evidence, not proof of final APK contents or runtime behavior.
- Record the possible x86 coverage gap: Unity project flags mean ARMv7 + X86, while no x86 JNI pair was present in the selected AAR. Final APK ABI layout remains NOT_VERIFIED.

### EndGVR / confirm OpenSaberVR Android plugin selection
- Verify the pinned Unity importer metadata: AndroidUniversal OVRPlugin AAR (1,131,616 bytes, blob `b21f86ec985ca0976d1e292f57cb21c83d20fb34`) is Android-enabled; ordinary Android AAR (550,862 bytes, blob `62ef1fd821bdb2714b7dd4af712103984a23f533`) is disabled.
- Retain the 52 undefined `vrapi_*` imports and 75 companion exports as the selected AndroidUniversal source-AAR baseline, while keeping final APK ABI contents and runtime calls NOT_VERIFIED.
- Decode Unity 2019.2 `AndroidTargetArchitectures: 5` as ARMv7 (1) + X86 (4), with ARM64 excluded; the selected AAR contains ARMv7/ARM64 pairs but no x86 JNI pair in the inspected entries, so final APK packaging needs direct validation.
- Keep the measured source wrapper version 1.41.0 distinct from the Unity package manifest's `com.unity.xr.oculus.android` version 1.38.3.

### APK development reports / native ELF evidence
- Include bounded ELF metadata, DT_NEEDED, SONAME/RPATH/RUNPATH, imported/exported OVR/VrApi symbols and same-ABI dependency-resolution states in AI, technical and full copyable reports.
- Add report generator regression coverage for native symbol lists and `RESOLVED_IN_APK` evidence; preserve the disclaimer that link-time matching is not runtime proof.

## 2026-12-03

### EndGVR / package-local VrApi dependency resolution
- Extend the bounded ELF dynamic-symbol parser to distinguish undefined legacy imports from externally visible global/weak legacy exports.
- Add a same-APK, same-ABI resolver for DT_NEEDED libvrapi.so dependencies; compare each OVRPlugin vrapi_* import with exports in the bundled companion.
- Report RESOLVED_IN_APK, MISSING_BUNDLED_COMPANION, EXPORT_TABLE_UNVERIFIED and UNRESOLVED_IMPORTS separately; do not convert static evidence into a runtime success/failure claim.
- Surface the linker result in the imported APK card and add tests for ABI isolation, resolved exports, unresolved imports and unreadable export tables.

### OpenSaberVR Quest / measured Oculus OVRPlugin 1.41.0 native profile
- Inspect the checked-in OVRPlugin 1.41.0 AndroidUniversal AAR as a ZIP and statically parse its ARM64 and ARMv7 ELF libraries without loading or copying vendor binaries.
- Record that the selected AAR bundles both libOVRPlugin.so and libvrapi.so in each ABI directory; the OVRPlugin ELF imports libvrapi.so plus EGL/GLES, Android NDK and Vulkan-related dependencies.
- Record the 52 undefined vrapi_* imports required by this specific OVRPlugin build and the 75 defined vrapi_* exports found in its companion libvrapi.so.
- Document the managed wrapper/package version discrepancy (1.41.0 wrapper vs 1.38.3 Unity package) and the AAR importer metadata selecting AndroidUniversal while disabling the standard Android AAR.
- Add a synthetic ARM64 ELF regression fixture containing the complete 52-symbol VrApi import baseline and its actual DT_NEEDED dependency set.
- Correct the generic namespace note: a host-app sidecar does not satisfy a foreign app dependency, but this selected OVRPlugin AAR packages its own libvrapi.so in the game dependency bundle.
- Keep all vendor SDK source and binary payloads out of NextVRera; no OVR bridge, APK modification, signature bypass or physical game launch is claimed.

## 2026-12-03

### EndGVR / ELF linker metadata and ABI consistency
- Parse DT_SONAME, DT_RPATH and DT_RUNPATH alongside DT_NEEDED so static APK reports show the declared library identity and search hints without pretending the Android linker will honor a host-app path in a foreign process.
- Compare each ELF machine/class ABI with its APK lib/<abi>/ archive directory; treat a known mismatch as a native-load blocker and expose it in the compatibility card.
- Add ARM64/ARMv7 regression coverage for matching and mismatched ELF ABI directories, plus synthetic SONAME/RPATH/RUNPATH metadata.
### EndGVR / native APK ELF contract audit
- Add a bounded read-only ELF dynamic-section inspector for packaged APK libraries: ELF class, machine/ABI, PT_DYNAMIC DT_NEEDED and undefined vrapi_*/ovrp_* / selected OpenXR imports.
- Keep ELF import evidence separate from printable-string heuristics and runtime telemetry; malformed or truncated files fail closed and never become compatibility verdicts.
- Surface direct libvrapi.so dependencies and the relevant native ABI/import list in the legacy Oculus/Gear VR APK assessment.
- Explain Android linker namespace isolation in the report: a host-app sidecar library does not automatically satisfy a different game's DT_NEEDED dependency.
- Explicitly retain the current non-goals: no APK repackaging, signature bypass, silent injection or proprietary runtime binaries.
- Add synthetic ELF parser regression fixtures and run the existing native EndGVR VrModeCoordinator host tests in Android CI.

## 2026-12-03

### NextVRera XR Shell home and game return flow
- Add a dedicated XR Shell as the app's launcher Activity instead of opening the mode selector first; keep Sandbox, library, APK manager and diagnostics reachable as explicit shell actions.
- Surface the live EndXR session phase, caller package, runtime PID, composition-frame count and event age on the shell home screen, with a manual refresh action.
- Cache only the last observed game package so the shell can offer a return/relaunch shortcut when that installed app exposes a launcher Activity; never force-stop or silently relaunch another app.
- Keep third-party games in their own Android process/task. The Shell remains the previous NextVRera task and is restored when Android returns to it; this change does not claim an in-game overlay or foreign-Activity embedding.
- Keep Game Library's back action pointed at the XR Shell and add a stable accessibility description for its Quest APK import action.
- When the APK manager is opened directly from the Shell, retain that origin as an explicit navigation flag; after the post-launch diagnostic is dismissed, finish the manager and reveal the Shell. Opening it from Game Library keeps the existing return-to-library behavior.
- Reset the Shell home ScrollView to its top when the Activity resumes, so returning from the secondary Mode Selector or a launched game consistently reveals the home actions rather than restoring an off-screen lower section.
- Update emulator navigation smoke coverage to exercise Shell → Game Library → Shell → Mode Selector → Shell and locate the APK import action through its accessibility contract.
- Do not auto-grant permissions, start the camera, change runtime selection, or alter MediaPipe, FP16, or INT8 tracking paths.

## 2026-12-02

### Legacy Oculus Unity XR detection for Quest APK compatibility
- Extend EndGvr's legacy Oculus classifier beyond libvrapi.so to recognize libOVRPlugin.so, libvrintegrationloader.so, OVRPlugin AAR/DLL payloads, libvrapi.so/vrintegrationloader DT_NEEDED strings, and specific OVRPlugin/OVRManager/OVRCameraRig/ovrp_* markers.
- Route legacy-only Oculus Unity XR APKs to the legacy compatibility path instead of incorrectly presenting them as ordinary Quest-runtime candidates for the OpenXR preflight.
- Keep hybrid APKs containing both OpenXR Loader and legacy OVR markers on the OpenXR candidate route, but add an explicit warning that static packaging cannot prove which Unity XR provider is selected at runtime.
- Add regression tests for OVRPlugin native library and wrapper markers, update the existing OVR-only route expectation, and preserve the Gear VR vs generic Oculus distinction.
- Document the OpenSaberVR-Quest source evidence: Unity 2019.2.4f1, Oculus Android XR package 1.38.3, Oculus Android target, and OVRManager/OVRPlugin scripts with no OpenXR package declaration.
- Do not claim OVRPlugin/VrApi emulation; actual support still requires a separate compatibility implementation or a source rebuild to Khronos OpenXR.

## 2026-12-02

### NextVRera / EndXR Game Host and live third-party session visibility
- Promote the existing Game Library to the in-app control center for Quest APK launches and EndXR session supervision; relabel the APK entry point so the managed launch route is discoverable.
- Add a read-only session monitor over the existing package-scoped EndXR runtime-event provider. Surface the actual game package, runtime PID, instance/session lifecycle, last event age, periodic successfully composed projection-frame count, and available trace failure/success stages.
- Classify no events, instance-only, session-ready, waiting-for-first-frame, active composition, stale frame flow, and stopped sessions with explicit stale thresholds; never infer physical display scan-out from xrEndFrame telemetry.
- Refresh the live session panel whenever the user returns to the Game Library and provide a manual refresh action; do not start a second diagnostic APK or auto-grant game permissions.
- Document Android's third-party Activity embedding boundary: Jetpack Activity Embedding does not embed arbitrary foreign-app activities across process/task ownership. Keep the game as a separate Android process while NextVRera owns launch, permissions, session visibility, and return-to-library diagnostics.
- Preserve the existing EndXR runtime, MediaPipe default, FP16 runner, and INT8 work without changing runtime selection or camera policy.
- Fix JVM test isolation by deferring Android `Uri.parse()` until `EndXrGameSessionMonitor.read()` is called; pure lifecycle classification no longer invokes Android framework stubs during object initialization.

## 2026-12-02

### Align the isolated DSP probe with Qualcomm QAIRT 2.42
- Upgrade only `:litert-dsp-probe` to TensorFlow Lite Interpreter 2.17.0, QNN Runtime 2.42.0 and QNN LiteRT Delegate 2.42.0, matching the Qualcomm hand-gesture W8A8 release toolchain.
- Keep the strict `DSP_BACKEND` route, MobileNet INT8 control, explicit CPU reference action, and the existing V66 skeleton preflight. No HTP selection or automatic fallback is introduced.
- Emit the pinned runtime/delegate/Interpreter dependency versions in each diagnostic report so device results can be tied to the exact APK.
- Bump the isolated probe APK to 0.5.0. The main NextVRera app, MediaPipe default tracker and HTP probe dependencies are unchanged.
- This is a compatibility upgrade to validate on-device, not a claim that the new runtime already passes on the Redmi or that the FLOAT32 hand models have become DSP-compatible.

### Remove the inactive native delegate-construction prototype
- Replace the unused custom JNI `TfLiteDelegate*` creation/profiling bridge with a read-only QNN library/symbol inspector.
- Stop calling the unverified native delegate ABI or the guessed delegate API-version function signature. The active inference path continues to use Qualcomm's packaged Java `QnnDelegate`.
- Per-op profiling remains disabled and operator placement remains `NOT_VERIFIED` until a supported profile path is independently validated.

## 2026-12-02

### Correctly recognize Qualcomm TFLite delegation log format
- Parse the Qualcomm/TFLite runtime's actual `Replacing N out of N node(s) with delegate ... yielding P partitions` message in addition to the older delegated-node summary.
- Add a regression test matching the Redmi Note 13 DSP diagnostic log so full graph delegation is not falsely reported as `NOT_REPORTED`.
- This corrects the probe's verdict parser only; it does not change delegate selection, model execution or the separate `operatorPlacement=NOT_VERIFIED` limitation.

## 2026-12-02

### Reuse the previously validated MobileNet INT8 DSP control
- Add the exact MobileNet V1 224 quantized model used by the earlier Hardware Probe as a control inside the existing DSP probe; pin its immutable Git revision, 4,276,352-byte size and Git blob SHA-1.
- Run the MobileNet control first through the same Qualcomm Java `QnnDelegate` and TFLite Interpreter path, with the original deterministic synthetic byte pattern and a 100-inference stability sample.
- Keep the CPU reference action separate and explicit; it is never an automatic fallback.
- Accept both signed INT8 and unsigned UINT8 tensors only when quantization scale and zero point are valid. Continue to reject FLOAT32 hand models before QNN delegate creation.

### LiteRT DSP Interpreter construction hardening
- Route strict DSP execution through Qualcomm's packaged Java `QnnDelegate` wrapper, matching the established Interpreter integration pattern already used by the HTP probe with TensorFlow Lite 2.16.1 and QNN 2.34.0.
- Stop injecting the experimental JNI-created external `TfLiteDelegate*` into `Interpreter.Options`; its exact native ABI compatibility with the pinned Interpreter build has not been independently established.
- Keep the native external-delegate/profiler bridge in the repository for investigation, but do not instantiate it in the active inference path. Per-op profiling is explicitly disabled rather than inferred from symbol presence.
- Preserve strict `DSP_BACKEND`, NNAPI/XNNPACK disabled, the INT8/UINT8 I/O preflight, and no automatic GPU/CPU fallback.
- CI compilation and JVM coverage remain required; physical Redmi Note 13 DSP invocation and operator placement are not claimed by this code change.


## 2026-11-29

### QNN DSP FLOAT32 compatibility gate
- Map QNN datatype code `0x0232` to `FLOAT32` using the QNN datatype encoding cross-checked against ONNX Runtime's QNN datatype conversion table.
- Add a no-delegate, metadata-only TFLite interpreter preflight before any QNN initialization; it records input/output tensor contracts but never invokes the model or performs CPU fallback inference.
- Require the QNN DSP probe model's input/output tensors to be INT8/UINT8 and stop early with a clear conversion requirement for FLOAT32 models.
- Add explicit stage-machine transitions and tests for tensor compatibility, datatype decoding and strict preflight ordering.
- Qualcomm's current QNN acceleration support documentation states the DSP backend supports quantized UINT8, while FLOAT32 models target other backends/precision paths. The current pinned MediaPipe hand assets are the FLOAT TFLite export.
- Keep this a diagnostic guard, not a claim that a quantized model is already available or that DSP operator placement is verified.


## 2026-11-29

### QNN DSP diagnostics from Redmi device report #4
- Start each model's PID-scoped logcat capture at the live tail (`-T 1`) so prior model runs and buffered system messages are not re-attributed to the current model.
- Store native logs under model-specific block names and record a compact assessment of QNN datatype warnings, backend initialization failures, DSP skeleton load failures/retries and delegated-node coverage.
- Preserve unknown Qualcomm datatype values as raw hexadecimal identifiers; do not infer a TFLite/QNN tensor type from the log code alone.
- Downgrade a strict invocation to INCOMPLETE when native datatype/backend/skeleton errors are observed, full delegated-node coverage is absent, or fresh log capture is unavailable. Partial TFLite delegate partitioning leaves un-delegated operators on CPU by default; disabling NNAPI/XNNPACK does not disable TFLite CPU kernels. A returned Interpreter invocation alone is not a clean DSP validation.
- Require delegatedNodes == totalNodes before calling the diagnostic invocation clean; a partial QNN partition is not a DSP-only run. Keep operator placement NOT_VERIFIED until a captured profile is successfully decoded and independently reviewed; no changes to MediaPipe, EndXR or the main runtime.


## 2026-11-29

### Qualcomm QNN per-operation profiling
- Use QAIRT 2.34.0's documented external-delegate option `profiling=2` to enable Per Op Profiling when the pinned delegate exports the required plugin and profiler C symbols.
- Create the QNN DSP delegate through `tflite_plugin_create_delegate`, pass explicit DSP backend/library/skeleton paths, retrieve `TfLiteQnnDelegateGetProfilingResult`, and destroy it through the matching plugin destroy function.
- Preserve the existing Java `QnnDelegate` DSP path when the external profiling symbols are absent; this is still QNN DSP, not a CPU/GPU fallback, and remains explicitly unverified for operator placement.
- Capture PID-scoped QNN/TFLite logcat and parse Qualcomm's documented delegated-node / partition summary when emitted.
- Save bounded raw per-op profile buffers in app-private storage and include recent profile artifacts in the user-requested ZIP for later decoding with `qtld-profile-viewer`.
- Record whether the warm-up profile clear succeeded and choose the matching `qtld-profile-viewer --num_warmup` value; mark latency as profiling-overhead-inclusive when Per Op Profiling is enabled.
- Keep the DSP probe isolated; no MediaPipe, main app, EndXR or camera behavior changes.

## 2026-11-29

### QNN profiler API surface diagnostics
- Record the actual Java methods and fields shipped by QNN 2.34.0's `QnnDelegate` wrapper and TensorFlow Lite `Delegate` interfaces.
- Add a read-only native `dlsym` inventory for Qualcomm's delegate profiling entry points (`TfLiteQnnDelegateGetProfilingResult`, clear/create/options/delete) and QNN profile symbols.
- Keep the strict QNN execution path unchanged: the diagnostic does not call profiler APIs, mutate delegate options, or claim operator placement.
- Build the native symbol inspector only into the isolated DSP probe APK and require it in CI package validation.
- This identifies whether the pinned Java/native package exposes a supported route to per-op profiling before attempting a native integration.


## 2026-11-29

### Qualcomm CDSP FastRPC visibility preflight
- Declare optional `libcdsprpc.so` in the isolated DSP probe manifest, as required for apps targeting Android 12+ to request vendor native libraries explicitly.
- Attempt to load the CDSP FastRPC client in the app class-loader namespace before constructing the QNN delegate or TensorFlow Lite Interpreter.
- Persist a clear preflight result and stop safely when the library is missing or hidden, rather than entering the native QNN path that previously ended in SIGSEGV.
- Add JVM regression tests for successful loading and linker-namespace failure.
- This is a visibility check, not proof of DSP availability or operator placement; the OEM vendor public-library allowlist still controls access.


## 2026-11-29

### Restore the known-working Qualcomm DSP skeleton loading path
- Stop passing Android `nativeLibraryDir` to QNN as the Hexagon skeleton search directory. Keep that directory for ARM64 host libraries such as `libQnnDsp.so`.
- Extract packaged `libQnn*Skel.so` images from the APK (including split APKs) into app-private `noBackupFilesDir/qnn-dsp-skeletons`, validate little-endian ELF32 / Hexagon machine 164, and pass that directory to `setSkelLibraryDir()`.
- Align Interpreter options with the previous working DSP integration: explicitly disable NNAPI and XNNPACK, but do not impose a new single-thread setting.
- Keep strict DSP-only behavior and `operatorPlacement=NOT_VERIFIED`; this fixes a concrete skeleton-directory mismatch but does not claim that FastRPC or DSP execution is now proven.

### Android CI compile fix
- Replace the inaccessible ScrollView.LayoutParams reference with the public ViewGroup.LayoutParams API when attaching the diagnostic page to the scroll container.
- Fixes the three Kotlin unresolved-reference errors reported at ProbeActivity.kt lines 121–123; no runtime behavior or DSP backend selection changes.

### LiteRT DSP probe crash-log formatting
- Separate crash records with real newline characters instead of literal backslash-n text, and avoid a leading blank line in a new crash log.
- Fix the crash-log copy confirmation/error text to render on separate lines.
- Align the manifest's requested orientation with the portrait-only diagnostic activity.

### LiteRT DSP probe phone layout
- Switch the standalone diagnostic screen to portrait orientation and place all actions plus the diagnostic journal in one vertically scrollable page, so controls remain reachable on phone-sized displays.


### Persistent application crash log for LiteRT DSP probe
- Add an app-private bounded crash log that captures uncaught Java/Kotlin exceptions, thread name, exception type/message, stack trace and the last durable diagnostic journal context.
- On the next launch, append Android `ApplicationExitInfo` records (including native crash reason/status, PSS/RSS and tombstone availability) to the crash log. Raw native tombstone protobuf files remain separately included in ZIP diagnostics.
- Add UI actions to view and copy the crash log without relying on an external PC/logcat session.
- Include the crash log in exported ZIP bundles. Native fatal signals cannot be intercepted by an in-process Java handler; recovery relies on Android process-exit metadata and the system-provided tombstone after restart.


### LiteRT / Qualcomm DSP native payload loading
- Explicitly enable Android native-library extraction in the isolated DSP probe so QNN's configured `nativeLibraryDir` can contain the shared libraries and Hexagon DSP skeleton files expected by the Qualcomm delegate.
- Before crossing the native Interpreter-construction boundary, verify that `libQnnDsp.so` is an AArch64 ELF and `libQnnDspV66Skel.so` is a Hexagon ELF in the actual runtime directory; missing or misclassified payloads now produce a readable preflight failure instead of a blind native attempt.
- Extend CI APK validation to require both DSP payload files in the arm64 package.
- Keep this as a packaging/preflight correction, not a claim that the device's OEM firmware permits DSP execution or that operator placement is verified.


### LiteRT / Qualcomm DSP native crash investigation
- Add an explicit no-delegate TensorFlow Lite reference control as a separate user-selected diagnostic action; it never runs automatically after a strict DSP failure and is never reported as a DSP pass.
- Import the previous process exit history through Android `ApplicationExitInfo` on app startup; preserve native crash reason, signal status, process name, timestamp, PSS/RSS and the system description when available.
- On Android 12+ save an available native crash tombstone stream as a raw bounded protobuf file; do not claim to decode it or rely on it always being available.
- Add a bounded ZIP export containing current and archived reports, environment/native-library inventory and available raw tombstones.
- Add ELF header inspection for class, byte order and machine identifiers to distinguish ARM host libraries from Hexagon DSP payloads without asserting QNN compatibility from headers alone.
- Add a monotonic stage machine with separate strict-QNN and no-delegate reference paths; reject cross-mode stage transitions.
- Expand latency output to min/median/p90/p95/max/mean/standard deviation and add JVM tests for timing, stage transitions, ELF headers and pinned model metadata.
- Preserve strict DSP-only behavior, disable NNAPI/XNNPACK, leave operator placement `NOT_VERIFIED`, and keep MediaPipe, the primary app, EndXR and camera handling unchanged.

### LiteRT / Qualcomm DSP diagnostic hardening
- Move QNN delegate construction inside the guarded execution path and persist stage breadcrumbs before native QNN/TFLite boundaries; native SIGABRT/SIGSEGV remain process-fatal and are not misreported as catchable exceptions.
- Add an app-private, synchronously flushed diagnostic journal with device ABI/SDK metadata, native-library directory inventory, full Java stack traces, and a copyable report that survives Activity recreation/process restart.
- Guard the complete background-task lifecycle with a single finally path so busy controls are restored after catchable failures.
- Record tensor metadata and per-model execution stages; preserve strict DSP-only behavior and explicitly keep operator placement NOT_VERIFIED.

### LiteRT / Qualcomm DSP diagnostic
- Add an isolated `litert-dsp-probe` APK using TensorFlow Lite Interpreter 2.16.1 and QNN 2.34.0; keep legacy QNN dependencies out of the main Play-services LiteRT app.
- Add integrity-pinned, explicit-download Qualcomm Hand Detector and Hand Landmark models with size and SHA-256 verification.
- Add strict QNN `DSP_BACKEND` delegate initialization and inference diagnostics for both models, including tensor signatures, warm-up, median/P95 latency, and copyable reports.
- Keep operator placement explicitly `NOT_VERIFIED`; zero-filled input tests invocation only, not detection quality. No camera or tracker is activated.



## 2026-11-29

### NextVRera / RTMPose INT8
- Hardened the TFLite tensor validator against non-finite scales, invalid zero-point ranges, and malformed per-axis quantization metadata.
- Clarified that the float-tensor inventory includes constants/intermediates and is not an operator-coverage verdict.
- Added regression tests for valid INT8/UINT8 metadata, invalid scales/ranges/axes, FP16 rejection, SimCC shapes, and float-inventory wording.
- Added the validator regression suite to the existing Android CI workflow.
- Recorded the official MMDeploy limitation: RTMPose deployment export is documented, but its documented PTQ workflow does not establish a TFLite/LiteRT INT8 conversion path.
- Identified Google LiteRT Torch PT2E static quantization as the preferred exporter prototype and recorded the existing RTMPose-Hand SafeRMSNorm/GAU graph rewrites that must be reproduced before parity testing.
- Added an executable Hand5 PT2E static-quantization exporter prototype with calibration/held-out dataset separation, actual tensor metadata checks, decoded 21-joint parity reports, and optional FP16 reference comparison.
- Added MIT attribution/license notice for the published RTMPose-Hand LiteRT conversion reference adapted by the exporter prototype; clarified that its upstream script itself produces FP32/FP16, not INT8.
- Added Python regression and syntax checks to Android CI; these checks do not download model weights or claim that a device INT8 artifact exists.
- Added a strict TFLite tensor-contract validator for future RTMPose-Hand INT8 artifacts.
- Explicitly distinguish the existing FP16 GPU runner from an actual INT8 model; the validator does not claim quantization, numerical parity, or DSP/HTP placement.
- Documented the independent ROI-detector requirement and staged device acceptance gates before provider registration.
- Pinned the official MMPose Hand5 source checkpoint/config and documented calibration, held-out parity, and strict backend acceptance requirements.


## 2026-11-28

### Qualcomm QNN HTP probe hardening
- Correct the probe's evidence wording: requesting the QNN HTP delegate and completing an Interpreter invocation do not prove every operator ran on HTP; LiteRT may retain unsupported partitions on builtin CPU kernels.
- Report all model input tensors instead of assuming exactly one FLOAT32 input, and keep HTP placement explicitly unverified until backend/operator evidence is available.
- Fix the probe report contract so execution evidence is represented in `HtpReport` and surfaced by the diagnostic screen.
- Label the current invocation honestly as synthetic zero-filled input: it validates model/delegate invocation only, not camera preprocessing, hand detection, two-hand tracking, or DSP-only placement.
- Rename the action from a strict HTP test to a QNN HTP delegate probe because unsupported graph partitions may still execute on CPU.


### NextVRera / Qualcomm standalone tracker foundations
- Import the pinned Qualcomm palm/landmark model anchor and tensor adapters with explicit provenance and license.
- Correct palm ROI generation to match pinned BlazePalm box-mode geometry (`dy=-0.5`, `dscale=2.6`, square ROI) and replace greedy suppression with confidence-weighted NMS over boxes and keypoints.
- Add regression coverage for ROI geometry and weighted suppression; keep the adapters disconnected from provider registration until QNN backend execution and physical-device validation are proven.


### NextVRera / emulator smoke coverage
- Make the Sandbox tracking-provider selector smoke test mode-aware (AUTO/MANUAL), wait for actionable dialog content, and preserve a selector screenshot before assertions so UI failures are diagnosable.
- After returning from the external OpenXR probe, wait for the always-visible EndXR diagnostics action to reappear, save a screenshot, and fail with an explicit restoration error instead of dereferencing a missing UiObject2.
- Explicitly wait for the missing-probe AlertDialog to disappear after tapping Close; use Back only as a deterministic fallback if Android 15 leaves the modal accessibility window active, and verify Sandbox restoration before continuing.
- Verify the actual underlying diagnostics action is accessible after dialog dismissal before continuing, since a missing accessibility root can make a modal appear absent while it still blocks Sandbox controls.

### NextVRera / EndXR runtime readiness
### NextVRera / external OpenXR compatibility
- Added a conservative stage-by-stage assessment to the separate Khronos-loader client probe, covering service discovery, RuntimeBroker, loader, instance/system, stereo, GLES session, swapchain, frame/projection, hand tracking, input IPC and cleanup.
- Distinguish VERIFIED, PARTIAL, FAILED, BLOCKED, NOT_RUN and UNKNOWN; skipped or missing evidence is never promoted to success.
- Identify the first recorded failure in OpenXR call order and attach targeted next-step guidance.
- Add a structured JSON assessment export and one-tap copy/share actions to the external probe screen.
- Extend JVM regression tests for broker precedence, unavailable runtime, projection rejection, hand-tracking capability, input permission, missing evidence, JSON escaping and cleanup.
- Extend emulator instrumentation to validate and publish the structured report alongside raw diagnostics.
- Keep the last eight compact stage-only assessments in app-private storage and compare each run with the previous run to highlight verified-stage regressions and improvements; raw traces, camera data and native paths are not persisted.
- Add regression coverage for history ordering, bounded retention, status transitions, malformed storage and privacy boundaries.
- Correct the loader-validation documentation to describe swapchain-image FBO readback accurately; it is not compositor/display readback.
- Add an offline OpenXR result-code catalogue with stage-aware next steps, retry guidance and safe handling for unknown or vendor-specific errors.
- Generate a prioritized, read-only recovery plan: reconcile report contradictions first, then address the earliest failed prerequisite, then capture missing evidence. Lost sessions/instances are never retried with stale handles.
- Add per-stage field-presence coverage for all 15 diagnostic stages, including missing keys and NOT_APPLICABLE handling for skipped stages; explicitly do not convert field completeness into a compatibility score or VERIFIED verdict.
- Cross-check service and loader reports for contradictory instance/session/swapchain/frame/projection/hand-tracking/input evidence before export; retain original stage verdicts and surface integrity findings separately.
- Extend the JSON report with integrity findings and contextual first-failure diagnosis; preserve only compact stage snapshots in local history.
- Add JVM regression cases for result-code mapping, untrusted numeric values, duplicate log observations, prerequisite ordering, broker disagreement and cross-field contradictions.

- Added a conservative READY / DEGRADED / BLOCKED assessment combining runtime service metadata, the Khronos-selected RuntimeBroker provider, and the current native GLES/OpenXR self-test.
- Report the selected broker's provider/query failure distinctly instead of inferring provider visibility from a successful query string.
- Added regression coverage for missing broker, failed query, wrong selected runtime, missing native library and failed native probe.
- Exposed the readiness report in the Sandbox RuntimeBroker diagnostic and clipboard output; it does not claim arbitrary Quest APK compatibility.

## 2026-11-27

### NextVRera / EndXR game diagnostics
- Added a distinct, explicit consent step for detailed OpenXR runtime tracing; lifecycle telemetry and controller input no longer silently imply trace permission.
- Reset legacy combined trace approvals once on upgrade, preserving input/lifecycle grants while requiring fresh trace confirmation.
- Added a trace-only revoke action that preserves controller and lifecycle access.
- Included the current game's bounded low-level OpenXR trace journal in the post-launch diagnostic report, including first failure stage and last successful stage.
- Corrected the EndXR runtime documentation: the loader negotiates up to OpenXR 1.1.65, while full OpenXR 1.1 conformance and third-party game compatibility remain unverified.

## 2026-11-24

### NextVRera tracking / Sandbox
- Added an always-visible Sandbox action to copy a complete tracking-health report, including service/provider state, monotonic freshness counters, camera policy and latency fields.
- Surfaced the current tracking health verdict in the live Sandbox status without enabling the front camera or changing the user camera switch.
- Kept local Sandbox and persistent EndXR service diagnostics on one stable key/value contract for easier Redmi device debugging.


## 2026-11-21

### NextVRera tracking / EndXR
- Added a copy-ready tracking health diagnostic formatter with explicit IDLE/HEALTHY/DEGRADED/STALE/RECOVERED verdicts.
- Kept the diagnostic contract monotonic and evidence-based: it reports accepted frames, gaps, stale transitions, recoveries and clear timestamps without fabricating poses.
- Added regression coverage for grace, stale and reacquisition verdicts so Sandbox/EndXR reports can consume one stable health contract.


## 2026-11-19

### NextVRera tracking / EndXR
- Added a monotonic tracking-health state machine for accepted frames, short inference gaps,
  stale input and recovery.
- Connected freshness checks to the persistent camera service watchdog.
- Stale hand/controller input is cleared once after the 450 ms freshness window; the service
  checks this state every 100 ms without treating an empty hand observation as lost tracking.
- Exposed health state, accepted-frame count, gaps, stale transitions and recoveries in diagnostics.
- Made input clearing deterministic in JVM tests while retaining Android elapsed-realtime timestamps
  on device.
- Kept camera selection policy unchanged: the front camera remains opt-in and is never enabled
  automatically.

- Extend legacy Oculus dependency detection to include the companion libvrintegrationloader.so and ELF references to libvrapi.so, including system DT_NEEDED strings that are not APK payload files.
