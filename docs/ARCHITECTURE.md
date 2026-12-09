# NextVRera architecture

## Project direction

NextVRera explores phone-based XR on Android. The phone provides the display, sensors, camera, input and application runtime; a smartphone viewer such as VR Shinecon can be used for stereoscopic viewing.

The Android OpenXR runtime is branded **GVXRS Mobile**; PC-to-phone streaming is **GVXRS Link**; and Gear VR compatibility research is **GVXRS Legacy**. They are independent runtime tracks inside one product family. Shared services such as tracking contracts and diagnostics should be reusable without coupling the runtime lifecycles.

## Naming and compatibility

NextVRera is the user-facing Android application. GVXRS (Global Virtual XR Series) is the technology family. The Android package ID, Kotlin package, native library filename and historical EndXR source/service identifiers remain unchanged for now so that app identity, permissions, IPC and OpenXR loader integration are not broken by a cosmetic rebrand.

## Main components

### Android application

The Kotlin application contains the game library, APK import and static analysis, Sandbox, device diagnostics, camera lifecycle and user-facing controls.

### Camera and hand tracking

- CameraX supplies camera frames for analysis.
- MediaPipe Tasks Vision Hand Landmarker detects up to two hands and their landmarks.
- Camera analysis uses a latest-frame strategy to avoid building a queue of stale frames.
- A user-started foreground service can keep camera-based hand tracking active while another application is in the foreground, subject to Android camera permissions and foreground-service rules.
- Pinch/grip values and approximate palm poses are published as input snapshots.

The estimated palm position is camera-relative and uses monocular depth heuristics. It is not calibrated room-space tracking and must not be described as true 6DoF.

### Input and IPC

The app has a normalized controller/action model for Sandbox and supported integrations.

The GVXRS Mobile runtime can read a snapshot from the app's exported read-only ContentProvider in a separate Android process. The producer publishes controller values, hand-pose estimates and phone head orientation with freshness limits; stale input is neutralized.

This is an early cross-process bridge, not Android-wide input injection. Android does not allow this app to globally capture another foreground application's gamepad events through the ordinary activity input path. Haptic output is not implemented.

The exported provider retains the signature permission `com.noyclic.questphonexr.permission.READ_INPUT_SNAPSHOT` as its default access rule. NextVRera can explicitly grant read-only access to the exact `controller_state` URI for one selected installed app after user confirmation. The approval is bound to the package's signing-certificate fingerprint and can be revoked; this transport grant does not make a game compatible unless it implements the GVXRS Mobile input contract. See [IPC security](IPC_SECURITY.md).

### GVXRS Mobile native OpenXR runtime

GVXRS Mobile is an app-owned native Android OpenXR runtime implementation. The native runtime library is built separately from the app's JNI library and exposes the Android runtime service metadata expected by the Khronos loader.

The current implementation includes:

- OpenXR loader negotiation.
- Instance and system entry points.
- Android GLES session and stereo view setup.
- Swapchain and frame-lifecycle entry points.
- Projection-layer composition in the in-process Sandbox path.
- An initial OpenXR Action / Input API surface.
- Estimated hand-pose input exposed through `POSE_INPUT` and `xrLocateSpace`, without OpenXR `TRACKED` flags.

The Sandbox has exercised its own stereo projection path. That proves the in-process diagnostic path, not that a separate game can render through GVXRS Mobile.


### Shared EndXR session/frame core

The loader-facing OpenXR session frontend and the in-app JNI lifecycle bridge use the same platform-independent `RuntimeCore` implementation. Each OpenXR session owns an independent core instance; the JNI bridge retains its legacy single-session facade. The core owns session lifecycle, frame identity, wait/begin/end phase validation and prediction arithmetic. OpenXR still owns Khronos handles, event delivery, extension semantics, graphics resources and GLES composition. This is staged convergence, not yet a complete runtime-wide Core or a system compositor.

The core is built as a position-independent static target and linked into both Android shared libraries. Host tests compile the same core source into the OpenXR runtime test so session/frame behavior is exercised without Android or EGL. Keep OpenXR-specific validation at the frontend boundary and never allow the core to fabricate graphics or tracking capabilities.

### EndXR TrackingHub — Stage 2

The loader-facing OpenXR frontend no longer owns a parallel global controller/hand input cache. A platform-independent `TrackingHub` stores left and right controller samples, estimated palm poses, and 26-joint samples behind one synchronized snapshot boundary. JNI/ContentProvider polling remains an input producer; OpenXR action and hand-location calls remain consumers.

Freshness is tracked independently for controller controls, palm pose, and the joint buffer. A new trigger sample cannot extend the lifetime of old hand joints, and a delayed joint update cannot revive an expired palm pose. The 300 ms acceptance window, finite-value/range checks, quaternion normalization, and 26 × 8 joint contract are covered by host-native tests. The hub has no Android, JNI, Binder, EGL, or Khronos dependency. Every new palm pose also invalidates the previous joint buffer until the matching joint payload arrives, so adjacent provider polls cannot be combined into a geometrically inconsistent hand.

### EndXR InputRouter — Stage 3

The platform-independent `InputRouter` owns interaction-profile priority, source availability, binding-component interpretation and controller/hand/hybrid action routing. The OpenXR frontend continues to own Khronos path handles, action-set/session validation, and conversion to OpenXR structures; it passes only validated bindings and synchronized input frames to the router.

Controller-style profiles can be driven by either a fresh controller channel or a complete fresh hand sample, allowing standard Touch bindings to be emulated for hand-only applications; this is a virtual mapping, not a claim that physical controllers are attached. `/interaction_profiles/ext/hand_interaction_ext` is available with a complete fresh hand sample, or with a fresh palm pose plus an active controller-style sample during joint-stream dropouts. The upstream controller-style trigger/grip values remain authoritative in hybrid mode; only hand-only mode derives pinch and grasp from the 26-joint sample. The index-point gesture remains separate. A fresh palm pose can activate pose actions without requiring `controller.active`.

Hand-only input does not synthesize physical thumbsticks or face buttons. Physical controller inputs remain routed only when the controller channel is active. The router is a mapping layer, not Android-wide gamepad capture, input injection, a 6DoF tracker, or a claim of third-party game compatibility.

### External OpenXR client probe

The `runtime-client-probe` module is a separate Android package. It uses the official Khronos Android OpenXR loader to test the boundary between an external app and GVXRS Mobile.

The probe records runtime service discovery, loader initialization, active-runtime availability, instance creation and—if the runtime is selected—HMD system discovery, GLES session creation, swapchain operations and a frame lifecycle.

Android RuntimeBroker selection is a separate step. Seeing the GVXRS Mobile service does not mean Android has selected it as the active runtime. The emulator currently has no RuntimeBroker provider, so `XR_ERROR_RUNTIME_UNAVAILABLE` can be the expected result there.

### PC tracking bridge and future GVXRS Link

The experimental PC bridge sends head-orientation and MediaPipe hand telemetry over UDP. The current tracking packet is a latest-state snapshot, not a reliable video transport.

It is not:
- a PC VR video streamer;
- a SteamVR driver;
- a calibrated room-space tracking system;
- proof that the PC can use the phone as a complete VR headset.

GVXRS Link is planned as a separate system with a PC host, Android client, video encoding/decoding, tracking transport and SteamVR integration. Linux is a first-class target; Windows support is also planned. None of those streaming components should be described as complete until implemented and tested. The proposed module boundaries, transport choices and staged implementation criteria are documented in [GVXRS Link streaming design](ENDVR_STREAMING_DESIGN.md).

### GVXRS Legacy — separate legacy Gear VR track

GVXRS Legacy is an isolated package inside the Android app for Gear VR evidence,
legacy dependency reports and future title-specific compatibility work. It
is not an extension of the modern OpenXR runtime and it must not change
GVXRS Mobile's loader, runtime service, IPC permission or Sandbox path.

The initial GVXRS Legacy code statically distinguishes explicit Samsung Gear VR
markers from generic legacy Oculus Mobile SDK evidence. It does not implement
VrApi, Gear VR Services, a legacy session compositor or APK execution. A
future native compatibility component should be designed only after a real
classic APK has been inspected and its required service/API calls are known.

### GVXRS Link — separate PC streaming track

GVXRS Link is the planned PC streaming system described above. It is not the Gear
VR compatibility layer.

## Runtime boundaries and compatibility

NextVRera does not emulate Meta/Oculus services. Quest-only APKs may require vendor APIs, extensions, input paths, graphics features or system services that GVXRS Mobile does not currently implement.

The APK analyzer performs static triage only. It can identify likely engines, XR markers, ABI and declared device requirements, but it cannot determine with certainty whether a game will run.

Each title must be evaluated separately. A successful loader probe or OpenXR instance creation is only one interoperability checkpoint, not proof of full game compatibility.

## Performance principles

- Keep the Android runtime and the basic phone-VR path lightweight.
- Make camera hand tracking optional when it is not needed.
- Use conservative render resolution and frame pacing on weaker phones.
- Measure sustained performance and thermal behaviour on real hardware.
- Treat 20–30 FPS as an initial target, not a measured result.
- For future GVXRS Link work, account for both game rendering and video encoding load on the PC.

## Testing strategy

Use separate checkpoints so a passing test cannot be mistaken for a later stage:

1. Native C++ unit tests.
2. Kotlin/JVM unit tests.
3. Android APK build and package validation.
4. Android emulator navigation and OpenXR diagnostic tests.
5. Physical-device camera, sensor and thermal tests.
6. RuntimeBroker selection and external Khronos-loader tests on the phone.
7. External GLES session, swapchain and frame-lifecycle validation.
8. Individual game compatibility tests.

## Rules for future changes

- Keep GVXRS Mobile, GVXRS Legacy and GVXRS Link as separate runtime tracks; share only stable, versioned contracts and platform services.
- Do not reintroduce Monado as a required dependency.
- Do not call the current implementation a complete or fully conformant general-purpose Quest runtime.
- Do not label estimated palm poses as tracked 6DoF controllers.
- Do not describe static APK analysis as a compatibility guarantee.
- Preserve the working Sandbox, MediaPipe and CI paths.
- Report runtime discovery, active-runtime selection, instance creation, session creation and frame rendering as distinct milestones.
- Prefer test evidence over percentage-based completion estimates.


### EndXR SpaceSystem — Stage 4
- Keep pose math and reference-frame transforms in the platform-independent shared core; OpenXR frontend remains responsible for handles, session ownership, extension rules and Khronos result codes.
- Validate finite positions and non-degenerate quaternions at reference/action-space creation, normalize accepted offsets once, and reject malformed poses with `XR_ERROR_POSE_INVALID`.
- Resolve LOCAL, VIEW and STAGE/LOCAL_FLOOR reference frames through one shared transform path. Cross-frame VIEW conversion requires a fresh head orientation; same-frame LOCAL/VIEW/STAGE offset conversion does not fabricate tracking.
- Stage origin remains a documented estimated floor offset from the runtime's configured eye-height constant. It is not physical floor calibration, room-scale tracking or metric 6DoF.
- Add a strict host-native SpaceSystem test suite for quaternion normalization, invalid values, composition/inversion, cross-frame freshness and stage-origin policy.
