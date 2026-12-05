## 2026-12-05

### RTMPose camera crop parity
- Added a bounded square-crop helper that mirrors Android `HandRoiCrop` sizing and origin rules: ceil-based side, 64 px minimum, source-bound cap, truncation-toward-zero origin, and edge clamping without synthetic gray padding.
- Switched COCO-WholeBody labelled validation crops to the runtime-equivalent geometry and aligned the default context scale with the Android estimator (1.6). Kept the original padded dataset crop helper intact for workflows that explicitly need it.
- Updated edge regression coverage to assert the exact runtime crop geometry. This improves preprocessing comparability; it does not claim model accuracy or INT8 parity.

## 2026-12-05

### RTMPose INT8 output decoding safeguards
- Hardened RTMPose LiteRT output dequantization: validate INT8/UINT8 dtype, integer zero-points and dtype range, finite positive scales, and per-axis dimension/axis compatibility before broadcasting. Added per-tensor and per-axis SimCC regression cases plus malformed-metadata rejection tests. This is metadata-path hardening, not a claim that INT8 parity has passed.

## Unreleased

- Hardened COCO-WholeBody hand import: preserve only exact integer visibility classes, reject fractional/bool labels and non-integer image dimensions, and add crop-transform, provenance, unsafe-path, edge-padding and deterministic candidate-sampling regression tests.

## Unreleased

- Hardened RTMPose landmark evaluation against float-valued visibility labels and boolean coordinates; added regression coverage.
- Stabilized Sandbox settings accessibility anchors and improved UI smoke-test failure artifacts.

## 2026-12-05

### RTMPose ground-truth evaluator: visibility-stratified error reporting
- Separate labelled-but-occluded (visibility=1) and visible (visibility=2) landmark errors so a model cannot appear accurate only because difficult occluded joints are hidden inside one aggregate.
- Preserve the overall PCK/error metrics and the per-joint report; report explicit NO_LABELS states instead of manufacturing zero-error values for missing joints or visibility groups.
- Harden the standalone scorer against fractional/boolean visibility values and non-finite model coordinates, even when called outside manifest validation.
- Add regression cases for occlusion stratification, missing visibility groups, malformed visibility and NaN predictions.
- This remains an evaluation/reporting improvement only. It does not improve or certify the INT8 model, and does not change runtime eligibility.

## 2026-12-05

### RTMPose ground-truth evaluator: expose per-joint failure patterns
- Extend labelled 21-point evaluation reports with per-joint sample coverage, mean/median/P95/max pixel error and PCK@4/@8. Joints with no visible labels are explicitly marked `NO_LABELS` rather than silently omitted.
- Preserve the existing aggregate metrics and smoke-only/runtime-ineligible semantics; synthetic CI labels remain plumbing-only and cannot be interpreted as model accuracy.
- Add regression assertions for per-joint aggregation on exact predictions.

## 2026-12-05

### RTMPose LiteRT: connect independent palm ROIs to the standalone tracker
- Add a dedicated LiteRT hand-landmark estimator adapter that accepts independently detected palm ROIs, creates a bounded square crop, applies the RTMPose ImageNet NCHW preprocessing and invokes one RTMPose inference per detected hand.
- The adapter implements the existing standalone LiteRT estimator contract, so it composes with the existing two-hand tracker for stable IDs, temporal association, bounded missed-frame handling and pinch estimation. It does not consume MediaPipe observations.
- Keep the palm detector as an injected independent component; this patch does not claim a new palm model or detector weights. Handedness and metric depth remain unavailable from RTMPose-Hand and are reported as UNKNOWN/empty rather than fabricated.
- Measure per-ROI RGB preprocessing time separately and expose it through the standalone tracker latency accounting.
- Add regression coverage for two independent ROIs, sequential inference, stable IDs across frames, invalid regions, inference failures, timeout handling and 90-degree camera rotation.
- The adapter waits on the camera-analysis worker for at most 250 ms by default. It must not be called from the UI thread. A timed-out inference is allowed to finish in the LiteRT worker so its input lease is not reused prematurely.
- This is integration plumbing and synthetic-test coverage only. It does not establish real-camera landmark accuracy, CPU performance on Redmi Note 13, or QNN/DSP placement.

# Changelog

## 2026-12-05

### RTMPose LiteRT: make CPU execution an explicit validation target
- Parameterize the existing LiteRT runner by an explicit accelerator while preserving GPU as the default. CPU initialization disables GPU initialization and compiles with `Accelerator.CPU`; runtime diagnostics report the actual requested accelerator.
- Allow a caller to provide a separately pinned model file and its integrity verifier. The existing FP16 model remains protected by its original SHA-256 verifier by default; a CPU-compatible FP32 model cannot be accepted accidentally through the default path.
- This is an execution-path prerequisite, not proof that the current FP16 or failed INT8 candidate runs accurately on CPU. A separately verified FP32 CPU artifact and device benchmark are still required before standalone RTMPose is considered working.

## 2026-12-05

### Exporter smoke report reviewed (run 47409794498, source HEAD 857f04dd)
- Full FP32 export and static LiteRT Quantizer 0.11.0 INT8 smoke completed; candidate is 14,418,912 bytes versus 55,312,268-byte FP32 baseline (about 74% smaller).
- Structural audit passed: 265 operators, zero float compute operators; input and both SimCC outputs are INT8 with affine quantization.
- Synthetic-only parity is poor: mean drift 4.954 px, P95 12.498 px, only 65.48% joints within 4 px; SimCC argmax agreement 13.89% (X) / 5.16% (Y). The smoke parity gate is intentionally not enforced, and the report correctly says `SMOKE_ONLY_NOT_FOR_RUNTIME` / `runtime_eligible=false`.
- These are synthetic fixture measurements, not real hand accuracy. The candidate must not be used by EndXR. Real Open Images calibration/held-out parity and a licensed 21-landmark evaluation remain required.

### HTP probe lifecycle and exporter CI diagnostics
- Move native QNN delegate construction inside the probe's guarded cleanup path so initialization exceptions are reported through the same failure path as interpreter errors.
- Bound isolated LiteRT Quantizer dependency installation to 25 minutes, configure finite pip network retries/timeouts, and retain the install log as a workflow artifact for diagnosing slow or failed package resolution.

### Isolated Qualcomm HTP probe: guarantee UI recovery after unexpected failures
- Wrap the full reference-model probe worker in exception handling and a single `finally` cleanup so unexpected model-store/runtime failures cannot leave the probe buttons permanently disabled.
- Preserve per-model QNN failure reporting and the explicit warning that delegate invocation does not prove full HTP placement.

### COCO-WholeBody importer: enforce the upstream boolean validity schema
- Confirm the upstream annotation format declares `face_valid`, `lefthand_valid`, `righthand_valid` and `foot_valid` as booleans. Keep strict boolean validation and reject numeric/string lookalikes instead of coercing them.
- Add a regression test for malformed numeric validity values. This is schema hardening only; no dataset was downloaded and no accuracy/device claim is made.

## 2026-12-05

## 2026-12-04

### Isolated LiteRT HTP probe: enforce the RTMPose-M Hand tensor contract

- Preflight tensor metadata with CPU LiteRT before QNN delegate creation, then re-check the shape/type contract against the QNN-enabled interpreter result; invalid layouts are rejected before HTP initialization.
- Require one INT8/UINT8 input tensor `[1,3,256,256]` and two INT8/UINT8 SimCC outputs `[1,21,512]` before the RTMPose-specific QNN test. Reject unrelated TFLite models and wrong layouts/resolutions before delegate initialization.
- Add unit tests for the expected contract, uint8-compatible tensors, float/wrong-layout tensors, and malformed SimCC output counts/shapes.

### Isolated LiteRT HTP probe: import and test a user-selected INT8 model
- Add bounded SAF import for a user-selected `.tflite` file, verify the FlatBuffer `TFL3` identifier and SHA-256, reject files larger than 128 MiB, and keep the verified model in the probe APK's private no-backup storage without touching the Qualcomm reference models.
- Add a dedicated QNN HTP delegate diagnostic for the selected artifact, showing model hash/size, tensor shapes/types, warm-up/median/P95, and explicit warnings that zero-filled input, requested delegate use, mixed CPU fallback and full HTP placement are not camera or placement proof.
- Add a copy-diagnostics button and unit tests for TFLite container validation/size limits; wire the HTP probe test task into Android CI. The probe remains isolated and does not change MediaPipe or activate RTMPose in the main runtime.

### RTMPose-M Hand: retain per-image license provenance through evaluation
- Preserve COCO-WholeBody sample source IDs, hand side, source URL and image license fields after manifest normalization so they are retained in final evaluation reports; add regression assertions.

### RTMPose-M Hand: add local, license-gated COCO-WholeBody 21-point validation import
- Add a local importer for COCO-WholeBody left/right 21-point hand labels. It requires explicit research/non-commercial acknowledgement, verifies per-image license metadata/source URLs, checks paths/dimensions, aligns crop geometry to the shared ROI helper and records per-sample provenance.
- Strengthen the ground-truth evaluator to require and retain image-level license/source data for COCO-WholeBody samples; no dataset files are downloaded or committed.

### RTMPose-M Hand: exercise the labelled evaluator against the INT8 artifact in CI
- Extend exporter smoke with an end-to-end LiteRT CPU invocation through the ground-truth evaluator, using generated dummy labels only to test loading, tensor contract, inference and report generation.
- Require the synthetic source marker and stamp the report `SMOKE_EVALUATOR_PLUMBING_ONLY`; dummy landmark errors/PCK are explicitly meaningless and never count as accuracy validation.

### RTMPose-M Hand: enforce integer SimCC tensor metadata in accuracy evaluator
- Require valid affine int8/uint8 quantization metadata on the model input and both SimCC outputs before measuring ground-truth accuracy; an integer-only internal graph alone is not enough to validate the public tensor contract.
- Make the README manifest example complete and correct for all 21 ordered Hand5 landmarks.

### RTMPose-M Hand: add ground-truth 21-landmark evaluation harness
- Add a separate evaluator for authorized 21-point hand-label datasets. It validates the canonical MMPose Hand5 keypoint order, declared license/source/attribution, per-image SHA-256, 256x256 crop coordinate space, visibility flags and safe relative paths.
- Report ground-truth pixel errors and PCK@2/@4/@8 independently from FP32-vs-INT8 parity; do not infer acceptance thresholds, DSP placement or runtime eligibility from CPU metrics.
- Add unit coverage for scoring, visibility masking, label order, malformed inputs, hash verification and coordinate bounds.

### RTMPose-M Hand: align real crop preparation with upstream validation
- Set the Open Images hand ROI context scale to 1.25, matching the pinned MMPose v1.3.2 `GetBBoxCenterScale` validation transform before `TopdownAffine`; cover this default with a regression test.
- Label Open Images outputs explicitly as bounding-box-only crops with no 21-landmark ground truth. PTQ reports now distinguish FP32-vs-INT8 parity from ground-truth landmark accuracy and require a separately licensed/authorized 21-point benchmark for accuracy claims.
- No checkpoint weights, training code, or runtime tracker behavior changed.

### RTMPose-M Hand: harden Open Images split manifest pairing
- Require either both Open Images train/calibration and validation/validation manifests or neither; reject a one-sided manifest instead of silently treating source-level leakage as clear. Validate that each manifest declares its expected split and reject mismatches.

### RTMPose-M Hand: normalize Open Images per-image license URI
- The official V7 image metadata stores license as a Creative Commons URL, not the short text label. Normalize the documented CC BY 2.0 URL and text alias before filtering; keep the exact original license string and canonical value in each crop's attribution manifest. Add a fixture using the official URL format and a rejection test for CC BY-NC 2.0.

### RTMPose-M Hand: add audited Open Images real-ROI preparation
- Add prepare_openimages_hand_rois.py for real Open Images Human-hand bounding-box crops. Resolve the class MID by display name from the supplied class CSV rather than hardcoding it. Images are downloaded separately using the official downloader; no images are bundled or committed.
- Filter by the requested per-image license (default CC BY 2.0), zero rotation, author/title/source URLs, high-confidence non-occluded/non-truncated/non-group/non-depiction hand boxes. Produce square context-padded 256x256 RGB ROIs and a per-image attribution manifest including source/crop SHA-256.
- Add deterministic ID-list-only mode compatible with the official Open Images downloader, enabling calibration and validation to be selected from separate dataset splits. The utility performs data preparation only and never trains or changes the checkpoint.
- Add PTQ validation that reads Open Images manifests and rejects source ImageID overlap between calibration and held-out validation directories, even if derived crop JPEG hashes differ. Add fixture tests for ROI creation, padding, license/metadata filters, image-list generation, stale-output protection and split leakage.
- Real-world parity has not yet been rerun with these crops. Synthetic CI remains smoke-only, with runtime_eligible=false; verify retained image licenses before using or redistributing the real crop set.


### RTMPose-M Hand static PTQ smoke gate semantics
- The LiteRT Quantizer smoke run proved the model can be quantized into a 265-operator integer-only graph and invoked on all 12 held-out synthetic smoke crops; zero float-connected compute operators and no CPU DIV failure were observed.
- Its decoded-joint parity on synthetic crops did not meet production thresholds (mean 4.954 px, P95 12.498 px, 65.48% within 4 px). This remains recorded as a failed parity gate; synthetic crops are not a meaningful real-hand accuracy dataset.
- Make the smoke exit policy explicit: structural/I/O/integer-graph/inference failures remain fatal, while parity failures on clearly labelled synthetic smoke data are reported but do not fail the pipeline. Reports now expose `parity_gate_passed` and `parity_gate_enforced`; non-smoke/real-crop exports still enforce all parity thresholds. `runtime_eligible` stays false for smoke artifacts.


### RTMPose-M Hand: add separate FP32 → LiteRT static PTQ experiment
- Add an optional official-checkpoint FP32 LiteRT export mode, with a bounded PyTorch-vs-LiteRT decoded-keypoint probe and a SHA-256-backed report. It can stop before the known-limited PT2E path.
- Add an isolated Google LiteRT Quantizer 0.11.0 static INT8 PTQ runner using `static_wi8_ai8`, representative calibration payloads, a separate held-out set, per-tensor input/output quantization metadata, full operator graph audit and decoded-joint parity gates.
- Pin `litert-quantizer==0.11.0` and `ai-edge-litert==2.3.0` in a dedicated requirements file; CI installs them in a separate virtual environment from MMPose/PyTorch/torchao.
- Add calibration payload tests for flatbuffer and signature inputs, ambiguous signatures, empty/bad-shape samples and non-finite data.
- Switch the default smoke workflow from the currently failing PT2E candidate to the FP32 baseline plus static LiteRT Quantizer route. Keep PT2E code for comparison; preserve synthetic smoke-only labeling. Any produced smoke candidate stays `runtime_eligible=false` even if CPU parity and integer graph checks pass; QNN and physical Redmi testing remain mandatory.
- The separate LiteRT Quantizer is an Alpha-stage package. Its operator coverage, runtime invocation and numerical parity are not claimed until the new workflow completes.

### RTMPose-M Hand PT2E capture mode and inference-failure diagnostics
- Keep the official eager RTMPose-M Hand source model in eval mode, then explicitly mark every captured, prepared and converted PT2E GraphModule as eval metadata before LiteRT conversion. PyTorch 2.10's `torch.export.export(...).module()` defaults its GraphModule training flag to true and its `.eval()` method is unsupported; the captured graph already contains the source model's eval-time computation, so the exporter updates only module-mode metadata.
- Add a regression test that proves exported graph mode can be corrected without invoking the unsupported `.eval()` method.
- Add bounded diagnostics for every TFLite `DIV` node: node index, numerator/denominator tensor names, shapes, dtypes, affine scales/zero-points and best-effort runtime value summaries. A denominator whose quantized values all equal its zero-point is explicitly identified as representing zero.
- Persist a machine-readable smoke report before aborting on LiteRT invoke failure, including the failing validation-crop hash, model/checkpoint hashes, module modes and DIV-node diagnostics. The failure remains fail-closed; no operator is silently replaced or excluded.
- These changes diagnose the observed node 363 CPU invoke failure; they do not yet establish INT8 parity, production image calibration, QNN placement or Redmi-device success.


### RTMPose-M Hand / selective upstream model construction
- Avoid the public MMPose init_model path in the exporter smoke preflight because MMPose 1.3.2 eagerly imports unrelated detector and transformer heads that require mmcv._ext, which mmcv-lite intentionally does not ship.
- Import the real upstream RTMCCHead, its actual normalization/GAU helpers and required codec/evaluation utilities through narrow namespace packages; keep the genuine MMDetection CSPNeXt registry/class path.
- Construct the pinned Hand5 backbone/head configuration directly, retain the real configured KLDiscretLoss required by RTMCCHead construction (it is not called by raw forward), omit decoder construction, and preserve the original SafeRMSNorm/GAU export rewrites.
- Load only the pinned official checkpoint through PyTorch's safe weights-only loader; fail closed if any backbone/head parameter is missing or has a shape mismatch.
- Extend exporter preflight to run both the real CSPNeXt backbone and RTMCCHead at 256x256, verify the expected 21x512 X/Y SimCC outputs, and assert that mmcv._ext was not imported. This remains a synthetic conversion smoke, not an accuracy or device-placement claim.


### RTMPose-M Hand INT8 CI dependency fix
- Install the pinned NumPy 1.26.4 dependency before the shared RTMPose Python regression suite in Android CI. This matches the dedicated exporter-smoke environment and prevents the scoped legacy-chumpy compatibility helper from failing during tests that run before the heavy export dependencies are installed.
- Keep the existing Pillow crop-audit dependency and all test coverage; this changes only CI environment setup and does not alter model/export behavior or runtime dependencies.

## 2026-12-02

### RTMPose-M Hand INT8 CI reliability
- Extended the scoped `chumpy` compatibility window to restore NumPy 1.24+ removed aliases (`bool`, `int`, `float`, `complex`, `object`, `unicode`, `str`) only while importing legacy chumpy 0.70, then removes only aliases introduced by this helper. Added regression coverage proving both NumPy and `inspect.getargspec` compatibility names are restored after the scope. The previous run exposed the NumPy alias failure after the Python 3.11 inspect issue was fixed.
- Added a scoped Python 3.11 compatibility alias for legacy `chumpy` import (`inspect.getargspec` → `inspect.getfullargspec`) and immediately restores the original `inspect` API after import. The preceding run installed all pinned dependencies but failed before model preflight because chumpy 0.70 still calls the removed API; this fix is isolated to import-time compatibility.
- Removed eager imports of `mmdet.structures` and `mmdet.structures.bbox` from the RTMPose-only exporter setup. Upstream MMPose inference uses `mmpose.structures`; MMDetection's detector data-sample/bbox initializer loads mask/RoI operators and `mmcv.ops.roi_align`, which is unrelated to the CSPNeXt hand model and unavailable in `mmcv-lite`. Keep the real MMDetection registry/backbone/utilities.
- Moved the complete RTMPose exporter/validator Python regression suite into the dedicated smoke workflow before the expensive PyTorch/MMEngine installation, so import-stub regressions fail fast and are verified by the same push-triggered pipeline.
- Fixed a regression exposed by the Android CI Python suite: an existing `sys.modules[\`mmdet\`]` sentinel without package metadata is preserved but no longer mistaken for an installed MMDetection package. Real MMDetection packages still take the selective upstream CSPNeXt import path; optional import stubs remain limited to missing package modules.
- Broadened the PR-branch push trigger to every update under `tracking/**`, removing path filters that could silently skip verification when a commit only updates workflow/docs/configuration. This is intentionally the reliable trigger while the workflow file is still introduced by PR #57 and is not yet available from the `main` base for pull-request event loading.
- Kept the `pull_request` trigger as a future path once the workflow is present on the base branch; current verification must be driven by branch pushes and must not require a manual Run workflow action.
- This change only updates the PR branch; `main` remains untouched. A resulting Actions run is still required to verify the trigger and the selective MMDetection/CSPNeXt preflight.

## 2026-12-02

### NextVRera / RTMPose INT8
- Fix the RTMPose exporter smoke import blocker by loading the real MMDetection 3.3.0 CSPNeXt, CSP layer and SPP bottleneck from their upstream modules without executing eager package initializers that import unrelated compiled `mmcv.ops`; also avoid the broad `mmdet.models.utils` initializer because its mask-only point-sampling import requires `mmcv._ext`. Retain real registry registration and fail closed if the actual CSPNeXt class is not registered.
- Strengthen the exporter preflight to assert the imported CSPNeXt comes from `mmdet.models.backbones.cspnext` and is the exact class registered in `mmdet.registry.MODELS`; do not treat an `mmcv-lite` placeholder or fake backbone as a successful import.
- Hardened optional MMPose/MMDetection import-stub setup so partial initialization failures restore `inspect.getsourcefile` and remove only temporary modules injected by the failed attempt; added a regression test.
- Pin and verify the exact official RTMPose-M Hand config, inherited runtime config, and checkpoint SHA-256 before executing the config or applying the narrow PyTorch safe-global allowlist; reject unpinned or remote checkpoint paths.
- Keep the verified checkpoint as a `Path` for integrity reporting but pass a string to MMPose and serialize its path as text in the JSON report.
- Hardened the Hand5 PT2E exporter so an exported candidate is rejected when decoded 21-joint parity exceeds explicit mean/P95/fraction-within-4px thresholds against the PyTorch source and optional FP16 reference.
- Added global and per-crop decoded-keypoint parity gates so one badly degraded crop cannot be hidden by a good dataset average; reject non-finite thresholds and metrics.
- Hardened parity-report validation against negative pixel errors, out-of-range percentages, and malformed/non-integral sample counts.
- Require exactly 21 decoded joints per validation image in parity reports, preventing internally inconsistent sample totals from passing.
- Add a maximum single-joint drift gate so one catastrophic landmark error cannot hide below the global P95 and per-crop average thresholds.
- Audit every calibration/validation crop before export, reject corrupt/tiny/non-square/duplicate images and full-directory split leakage, and use seeded random sampling with per-file SHA-256 manifests instead of filename-prefix sampling.
- Restore the process-wide `inspect.getsourcefile` hook after MMPose model initialization and avoid replacing already-imported optional modules with import stubs.
- Fix safe NumPy UInt8 dtype allowlisting for the official PyTorch checkpoint loader and stop shadowing an installed MMDetection registry; pin MMDetection 3.3.0 and verify the real CSPNeXt backbone import.
- Add a pinned RTMPose-M Hand export smoke workflow that downloads the official checkpoint/config and tests real PT2E-to-LiteRT conversion with clearly marked synthetic fixtures; run it automatically for matching pull-request updates and branch pushes, with manual dispatch retained only as an optional fallback. Smoke artifacts are explicitly blocked from runtime eligibility.
- Load official OpenMMLab checkpoint metadata using PyTorch's safe weights-only loader with a narrow NumPy safe-global allowlist, avoiding an unrestricted pickle fallback.
- Added a fail-closed LiteRT operator graph audit: the exporter rejects float-connected compute operators and unsupported non-integer tensor types, and reports quantize/dequantize boundaries separately. Fixed negative/zero validation-limit handling.
- Added regression tests for parity pass/fail, per-crop outliers, missing validation metrics, undersized validation sets, and invalid NaN/infinite thresholds.
- Clarified that these thresholds are model-reference regression gates, not labeled ground-truth accuracy or proof of QNN DSP/HTP placement.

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
- Register the upstream KLDiscretLoss module selectively from MMPose's classification-loss source instead of importing the broad losses catalogue or passing None to MMEngine's registry; keep the decoder disabled for raw SimCC export.
- Keep exporter-smoke automation on a single push trigger for tracking branches (plus manual dispatch) and scope concurrency by Git ref, avoiding duplicate push/pull_request runs cancelling one another.
- Fix the exporter preflight's CSPNeXt eval setup: the pinned upstream CSPNeXt.train() override returns None, so call `backbone.train(False)` separately instead of chaining `.eval()` and accidentally replacing the constructed model reference with None.
- Add only the observed `numpy.dtypes.Float32DType` to the pinned checkpoint's PyTorch `weights_only=True` safe-global allowlist alongside the previously required UInt8 dtype; cover the allowlist with a unit test and never fall back to unrestricted pickle loading.

## 2026-12-05

### RTMPose standalone LiteRT adapter test correction
- Correct the standalone estimator regression test to respect the validated `LiteRtPalmRegion` constructor contract: malformed detector regions are rejected at construction, before they can be passed to the estimator.
- Keep the separate failed-inference assertion, verifying that an inference failure returns no fabricated hand result.
- This is a test-contract correction only; it does not change runtime tracking behavior or claim real-camera accuracy.
