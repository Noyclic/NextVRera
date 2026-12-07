## 2026-12-05

### RTMPose camera crop parity
- Added a bounded square-crop helper that mirrors Android `HandRoiCrop` sizing and origin rules: ceil-based side, 64 px minimum, source-bound cap, truncation-toward-zero origin, and edge clamping without synthetic gray padding.
- Switched COCO-WholeBody labelled validation crops to the runtime-equivalent geometry and aligned the default context scale with the Android estimator (1.6). Kept the original padded dataset crop helper intact for workflows that explicitly need it.
- Updated edge regression coverage to assert the exact runtime crop geometry. This improves preprocessing comparability; it does not claim model accuracy or INT8 parity.

## 2026-12-07

### Palm INT8 gate criterion and paired no-hand comparison
- Replace the per-anchor retention gate with a frame-level recall gate (>= 95% at the app threshold); keep retention as a reported metric. The change was made after seeing the seed 20261205 results (retention 93.5%, frame recall 98.7%) and needs confirmation on an independent seed with a new human review.
- Add a paired no-hand false-positive comparison (exact one-sided sign test) and an optional `--max-fpr-increase-pp` limit that is off by default; no FPR acceptance threshold is chosen.
- Clamp logits to the score clip in the logit-error diagnostics so saturated anchors no longer look like a large error.

## 2026-12-06
- Added an explicit graph-audit diagnostic mode for RTMPose INT16-activation and leave-selected-ops-in-FLOAT parity sweeps. It reports permitted FLOAT/INT16 compute separately while retaining hard failures for unknown tensors and unsupported dtypes; default/production graph audits remain strict full-integer checks.

### Palm detector INT8 candidate pipeline
- Add `prepare_openimages_palm_frames.py` (whole-frame letterboxed palm-detector inputs from the licensed Open Images source photos) and `quantize_palm_detector_litert_ptq.py` (static W8A8 PTQ with an anchor-free FP32-parity gate for the pinned Qualcomm `HandDetector.tflite`), plus a `palm-detector-int8` job in the manual real-crop workflow.
- The DSP probe on a Redmi Note 13 4G showed the pinned hand models are float32 I/O and are rejected before delegation, while a quantized MobileNet control passes on the DSP; this builds the INT8 detector that the DSP path needs.
- The published Qualcomm model has no SignatureDef, which the LiteRT Quantizer's calibration needs; the tool writes a copy with a `serving_default` signature (input `image`, outputs `box_coords`/`box_scores`) and leaves graph and weights untouched.
- The candidate is never runtime eligible: provisional thresholds, positive-only held-out frames, and no QNN or on-device claim.
- Fixed score-head calibration clipping: negative-only branches now receive an explicit symmetric `[-clip, +clip]` range instead of an invalid interval produced by intersecting observed bounds. Missing/malformed score-chain ranges fail closed.
- Added a post-export score-output quantization gate for INT8/UINT8 dtype, full logit-range coverage, and 8-bit resolution, plus regression cases for the negative-only branch failure observed in CI. The candidate must be re-run; this fix does not imply parity, DSP, or runtime acceptance.
- Added Open Images image-level confidence=0 `Human hand` label selection to discover negative-frame candidates; machine labels and missing labels are ignored, and conflicting labels, any hand box, positive-manifest overlap, unsupported licences, rotation and missing attribution are rejected. These labels are candidate evidence only, not proof of pixel-level hand absence. The later visual-review gate below is required before Palm FPR can be measured.
- Clarified workflow log wording so image-level confidence=0 records are consistently called label-negative candidates, never verified no-hand frames before human inspection. The Palm report measures FP32/INT8 false-positive frames and threshold sweep separately from positive parity. No negative-FPR acceptance threshold is claimed.
- Made Palm `score_logit_clip=16` the manual workflow default so the symmetric score-chain calibration fix and post-export output gate run by default; `0` remains an explicit diagnostic bypass. Negative false-positive threshold is now a workflow input and the report includes 95% Wilson uncertainty intervals.
- Increased the default label-negative candidate selection target to 256 frames (minimum 128); the Open Images smoke found 1,515 eligible validation-image candidates under the current human-label, box-exclusion, licence, rotation and attribution filters. This count is not a visually reviewed no-hand sample.
- Fixed Bash array expansion in both verified-negative image-preparation calls so the argument array is expanded by Bash rather than passed literally.
- Aligned the Palm positive decision threshold default with the app setting (0.95), and made false-alarm comparison use the configured threshold instead of a hard-coded 0.95.
- The quantizer's negative-FPR evaluator requires at least 32 individually human-reviewed `no_hand_visible` frames; the manual workflow default minimum is 128 approved frames. The diagnostic FPR remains reported-only until the project owner chooses a quality limit.
- Closed a Palm parity-gate gap: box-size and all seven detector-keypoint drift metrics were already calculated, but previously did not affect PASS/REJECT. Added provisional mean/P95 limits for both and regression tests that prove material geometry drift now rejects a candidate.
- Hardened Palm parity against non-finite model tensors and aggregate metrics, rejected invalid/NaN/infinite custom quality thresholds, and made affine zero-point parsing strict so fractional/bool/out-of-range metadata cannot be silently coerced.
- Tightened Palm interpreter output validation to require the exact box/auxiliary and score tensor shapes instead of accepting unexpected ranks that merely shared the same first/last dimensions.
- Validated positive and negative manifests against file inventory, safe paths, unique source IDs, frame counts, and per-frame SHA-256; evaluation sampling now uses only manifest-listed frames.
- Hardened negative-manifest acceptance to require frame-by-frame confidence=0, allowed verification sources, consistent Human hand class/split, matching license and zero-rotation metadata, and valid attribution URLs; the aggregate source list must equal the observed per-frame source union.
- Hardened shared frame-manifest validation with strict JSON types, symlink/path-escape rejection, exact PNG inventory matching, and regression tests for untracked files and incomplete/forged per-frame provenance.
- Updated the Palm regression workflow triggers so changes to the negative-frame generator and its tests also rerun the provenance suite.
- Added source-data traceability to negative-frame manifests: SHA-256 digests for each annotation/metadata input and original human-label CSV row numbers/source/class/confidence retained per frame, with fail-closed row-reference validation and tampering tests.
- Set score-logit clip=16 as the quantizer CLI default as well as the workflow default; explicit clip=0 runs are rejected as diagnostic-only.
- Removed a duplicated float-output gate test and added threshold and manifest-tampering/sampling regression cases.
- Corrected the Palm negative-data assumption after visually inspecting the downloaded smoke artifact: one Open Images confidence=0 image contained a clearly visible thumbs-up. Such labels are now only candidate selection evidence; Palm FPR evaluation requires a completed hash-bound per-frame human review, and visible/uncertain frames are excluded. Candidate preparation now emits a pending template and contact sheets; unreviewed candidates cannot reach the evaluator.
- Added a fail-fast manual-workflow check for the downloaded candidate artifact: exact manifest/frame inventory, per-image SHA-256, review-template binding, embedded offline-review-page image bytes, and contact-sheet presence are validated before downloading the model or installing the quantizer environment. Unsafe PNG symlinks, duplicate IDs and malformed frame digests are rejected.
- Added a self-contained offline HTML visual-review page to candidate artifacts. It embeds the exact PNG bytes, presents per-frame no-hand/hand-visible/uncertain decisions, and exports the hash-bound review JSON only after the human reviewer confirms that every image was inspected.

## 2026-12-05

### RTMPose INT8 / real-crop candidate workflow
- Add a manual GitHub Actions workflow that prepares licensed Open Images V7 `Human hand` crops (calibration from `train`, held-out from `validation`), then runs the real FP32 export and static INT8 PTQ without `--smoke-test`.
- Pin the official Open Images `downloader.py` to an immutable commit and SHA-256; keep calibration and held-out source images disjoint and record source/licence/attribution manifests.
- The result is gated on FP32-vs-INT8 parity only. It is not ground-truth landmark accuracy and not a Hexagon DSP verification; the observed checkpoint SHA-256 is recorded for later pinning.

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
- Register the upstream KLDiscretLoss module selectively from MMPose's classification-loss source instead of importing the broad losses catalogue or passing None to MMEngine's registry; keep the decoder disabled for raw SimCC export.
- Keep exporter-smoke automation on a single push trigger for tracking branches (plus manual dispatch) and scope concurrency by Git ref, avoiding duplicate push/pull_request runs cancelling one another.
- Fix the exporter preflight's CSPNeXt eval setup: the pinned upstream CSPNeXt.train() override returns None, so call `backbone.train(False)` separately instead of chaining `.eval()` and accidentally replacing the constructed model reference with None.
- Add only the observed `numpy.dtypes.Float32DType` to the pinned checkpoint's PyTorch `weights_only=True` safe-global allowlist alongside the previously required UInt8 dtype; cover the allowlist with a unit test and never fall back to unrestricted pickle loading.

- Extend legacy Oculus dependency detection to include the companion libvrintegrationloader.so and ELF references to libvrapi.so, including system DT_NEEDED strings that are not APK payload files.

## 2026-12-05

### RTMPose standalone LiteRT adapter test correction
- Correct the standalone estimator regression test to respect the validated `LiteRtPalmRegion` constructor contract: malformed detector regions are rejected at construction, before they can be passed to the estimator.
- Keep the separate failed-inference assertion, verifying that an inference failure returns no fabricated hand result.
- This is a test-contract correction only; it does not change runtime tracking behavior or claim real-camera accuracy.


## 2026-12-07

### VERA-Hand held-out landmark benchmark importer
- Added a test-only importer for the official 52-video VERA-Hand/IPN Hand held-out test split. It validates frame inventory, image dimensions, 21-point MediaPipe-order landmarks, left/right labels, source-frame hashes, and non-overwriting outputs.
- Uses verified keypoint envelopes as proxy ROIs and the Android-compatible 1.6 context crop. This enables conditional landmark accuracy evaluation only; it is not detector recall, detector-box accuracy, or end-to-end tracking.
- Adds explicit \`unstratified_annotated_points\` evaluation semantics because VERA-Hand has no per-point occlusion labels. Visibility-stratified metrics are marked unavailable rather than fabricated.
- Enforces the official held-out source inventory by default (52 videos, 10,768 frames, 10,690 hand instances, 261 empty frames), with explicit override fields for synthetic tests/source revisions.
- Records the annotation JSON SHA-256, upstream annotation URL, and sorted source-video ID inventory in the generated manifest.
- Preserves repeated VERA-Hand source frames even when their image/crop content hashes match; duplicates are allowed only under a VERA-Hand TEST-only manifest flag. Adds a 90% minimum annotated-hand crop-retention gate with fail-closed partial-output cleanup.
- Adds canonical VERA hand-scale normalization (wrist-to-middle-MCP distance with same-video/side and global/side mean fallbacks) and reports normalized MPJPE plus micro PCK@0.02/0.05/0.10 after mapping crop-space errors back to source-frame pixels.
- Keeps explicit no-hand frames in a separate sidecar; VERA-Hand remains TEST-only and is never used for training/calibration. Source data license and attribution are retained as CC BY 4.0.
