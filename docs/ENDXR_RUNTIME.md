# EndXR Runtime — implementation status

## Direction

QuestPhoneXR includes an app-owned Android OpenXR runtime named **EndXR**. Monado is not a required dependency in the active architecture or build path.

EndXR is an early, minimal runtime implementation. It is not yet a conformant, general-purpose Quest runtime, and compatibility with third-party games has not been demonstrated on a physical phone.

## What exists now

- Native C++ runtime and frame-lifecycle code.
- A loader-facing native library, `libendxr_openxr.so`, built separately from the app JNI library.
- OpenXR loader negotiation through `xrNegotiateLoaderRuntimeInterface`. EndXR advertises a maximum runtime API version of OpenXR 1.1.65 and negotiates the highest version supported by both the loader and runtime. Requests must use major version 1 and minor version 0 or 1. The runtime includes the OpenXR 1.1 core `xrLocateSpaces` entry point; this is a partial implementation, not a claim of full OpenXR 1.1 conformance. The external diagnostic client is compiled with Khronos 1.1.65 headers but currently requests 1.0.0 explicitly.
- Android runtime service metadata for `org.khronos.openxr.OpenXRRuntimeService`, including the library filename and OpenXR major version.
- An OpenXR entry-point table covering loader bootstrap, instance, system, GLES session, stereo views, swapchain, frame lifecycle, spaces, projection-layer composition and the core Action / Input API command family.
- Action-set/action creation and destruction, per-instance path interning, suggested interaction-profile bindings, session attachment, `xrSyncActions`, boolean/float/vector/pose state queries, action spaces and localized source-name queries. These APIs are covered by native host tests.
- A read-only Android ContentProvider exposes input snapshots across the app-process boundary. EndXR starts a per-instance native polling worker after instance creation; Binder queries run on that worker at a bounded cadence, while `xrLocateViews`, `xrLocateSpace` and `xrSyncActions` consume cached state without synchronously querying Android IPC. The worker is stopped and joined before the runtime releases its global Activity reference. The default read permission remains signature-protected. QuestPhoneXR can issue a user-approved, read-only URI grant for the exact `controller_state` path to one selected installed launcher app; the approval is tied to that package's signing-certificate fingerprint and can be revoked. The paired diagnostic APK continues to use the signature permission directly.
- The native worker publishes validated snapshots into the platform-independent TrackingHub. Controller controls, palm poses and 26-joint buffers have independent freshness clocks; `xrSyncActions` can consume a coherent combined hand/controller snapshot without allowing an update in one channel to revive stale data in another. This is input-state integrity, not a claim of improved model accuracy or metric 6DoF. A new palm pose invalidates the previous joint buffer until its matching 26-joint payload is published.
- If two observations briefly claim the same hand, the camera encoder preserves that slot's previous tracking ID only while its sample is still within the existing 140 ms hold window. An unresolved slot is inactive, not remapped by observation order. A replacement ID starts with independent depth history. This does not improve the camera's inference rate or count a held pose as a new camera observation.
- A failed external input read clears cached controller/pose state and discards the cursor column map. Controller action state is neutral at the next sync if input is still unavailable. Action-space location immediately rejects a lost/expired hand and cannot reuse its pre-loss synchronized pose after a reconnect; the next sync can pick up the new sample.
- A user revocation first removes the exact package approval, then attempts both Android URI removals independently. Partial Android cleanup or grant rollback cannot restore app consent during reconciliation. Package/UID/scope cache results computed against the old consent revision are discarded. Reinstall/update reconciliation still requires an exact package and current signer match.
- A platform-independent InputRouter selects among controller, hand-only and hybrid sources. It allows controller-style profiles to be emulated from a complete fresh hand sample, while hand-interaction availability requires either a complete fresh hand sample or a fresh palm pose paired with an active controller-style channel. In hybrid mode the upstream trigger/grip values stay authoritative; hand-only pinch/grasp are derived from the 26-joint sample. A fresh palm pose can activate a pose action without a parallel controller-active flag. Hand-only input does not fabricate physical thumbsticks or face buttons.
- A user-started camera foreground service that can keep CameraX and MediaPipe tracking active while Sandbox is paused and another app is in the foreground, provided the user starts it while QuestPhoneXR is visible and grants camera permission. Android displays a persistent notification while the camera remains active. The service uses `START_STICKY` so Android can recreate it after reclaiming the process, and it restores the last selected camera settings; an explicit user stop remains non-sticky.
- MediaPipe pinch trigger, continuous 0..1 finger-closure grasp strength (with the existing three-or-more-finger power-grip threshold), and approximate left/right palm poses are mapped to the existing controller Action sample. Camera-derived stick axes and physical face buttons remain neutral.
- A basic `XR_EXT_hand_tracking` runtime path: tracker create/destroy and `xrLocateHandJointsEXT` for 26 joints per hand. MediaPipe's 21 landmarks are mapped to 26 OpenXR joints; the palm and four finger metacarpal bases are estimated. The Android provider transports fixed-size joint samples, and the native runtime supplies estimated positions/orientations with `POSITION_VALID` and `ORIENTATION_VALID`, deliberately without `TRACKED` flags.
- Partial `XR_EXT_hand_interaction` support: the runtime advertises the instance extension and accepts the `/interaction_profiles/ext/hand_interaction_ext` profile for both hands. The InputRouter derives pinch/grasp values and readiness from fresh joint data when that hand profile is selected; controller profiles retain their trigger/grip mappings in hybrid mode. `aim_activate_ext/value` is distinct from pinch: it uses an extended index finger with the middle/ring/little fingers curled, derived from the 26-joint sample; controller-only input falls back to the trigger. Grip uses the estimated palm pose; pinch uses a thumb/index tip midpoint; poke uses the index fingertip. These are camera-derived estimates, not independently tracked controller poses.
- Phone head orientation from the rotation-vector sensor. This is orientation-only; phone translation is not measured.
- Haptic entry points validate their inputs but return `XR_ERROR_FEATURE_UNSUPPORTED` until a device haptic transport exists.
- In-process Sandbox diagnostics have exercised 30 consecutive stereo projection frames and read back the expected left/right colors on the Sandbox EGL surface.
- A separate Android client APK can discover the exported EndXR service and runtime library path.
- The external client probe uses the official Khronos Android OpenXR loader and records loader initialization, runtime extension enumeration, `xrCreateInstance`, HMD system discovery, stereo view configuration and—if a runtime is available—an independent GLES session, swapchain and frame lifecycle.
- Runtime readiness reporting distinguishes partial Action API coverage from live controller input, 6DoF position tracking and OpenXR hand tracking.

The Sandbox result is scoped to the Sandbox EGL context. It does not establish that an unrelated game process has created an instance, session or frame.

### Android GLES clients with an omitted EGLConfig

Some Android Godot GLES clients send a null config in `XrGraphicsBindingOpenGLESAndroidKHR`. EndXR accepts this compatibility case only when the non-null display and context match the calling thread, EGL confirms this is an OpenGL ES context and reports a positive `EGL_CONFIG_ID`, and the config found on that display has the same ID. It does not select an arbitrary config or accept a context that was created without an identifiable config. The ordinary explicit-config path is unchanged.

The `xrCreateSession` trace records the presence of the display, context and supplied config separately and includes `egl_config_source` (for example `provided` or `recovered_from_current_context`). It does not record EGL handles. The Sandbox self-test first creates and destroys a session with an explicit config, then completes its stereo readback and teardown using the recovered-config session. This tests the Android path; actual BoredSaber session creation and submitted frames on Redmi must still be verified separately.

The EGL lookup may also be tested on a Linux host with EGL development headers and Mesa installed:

```sh
c++ -std=c++17 -Wall -Wextra -Werror -I app/src/main/cpp \
  app/src/test/cpp/endxr_egl_config_recovery_test.cpp -lEGL -o /tmp/endxr-egl-config-test
EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 /tmp/endxr-egl-config-test
```

### External GLES black-screen diagnostics

In Games → EndXR access, first enable detailed tracing for the target game. Select the same game again, choose black-screen diagnostics, and confirm the additional package- and signer-bound frame sampling permission. Prior trace grants do not enable readback. Revoking detailed tracing also revokes sampling. The renderer does no readback without a recent positive receipt from the telemetry provider and never calls `eglSwapBuffers` on the game's behalf.

An opt-in `endxrFrameSignal` trace entry classifies a few points in each submitted eye texture and in each half of the composed EGL draw buffer. `nonblack` means at least one sampled point had RGB above the near-black threshold; `near_black` describes the sampled points only; `unavailable` is not a black frame. If the read and draw surfaces differ, target samples are unavailable. The entry records the EGL buffer mode separately and always uses `present=not_observed`, because neither a back-buffer sample nor a successful blit proves physical display output. No actual pixel values, screenshots, saved files, or video are retained.

Host Mesa integration test (requires EGL/GLES development headers and libraries):
```sh
c++ -std=c++17 -Wall -Wextra -Werror -I app/src/main/cpp \
  app/src/test/cpp/endxr_gles_frame_probe_test.cpp -lEGL -lGLESv2 -o /tmp/endxr-frame-probe
EGL_PLATFORM=surfaceless /tmp/endxr-frame-probe
```

## Android runtime selection is a separate stage

EndXR's exported runtime service and native library can be discovered by a separate Android package. That is not the same as selecting EndXR as the active runtime.

The Khronos Android loader obtains active-runtime information from an Android RuntimeBroker content provider or a vendor system broker. The CI emulator currently has neither provider installed, so the external-loader test can correctly report `XR_ERROR_RUNTIME_UNAVAILABLE`.

The emulator test confirms that the official loader initializes and returns a diagnostic result without crashing. It does not prove that EndXR is selected or that `xrCreateInstance` succeeds.

See [OPENXR_LOADER_VALIDATION.md](OPENXR_LOADER_VALIDATION.md) for the probe stages and how to interpret the report.

The Sandbox **Copy EndXR diagnostics** report includes `capability_evidence.<capability>.<source>`
lines for the current bundled OpenXR self-test. A Vulkan hardware declaration comes from Android
PackageManager. The Vulkan runtime line comes from the bundled runtime's extension list and reports
whether it advertises a Vulkan binding. The two observations can coexist. The hardware version is
Android's packed Vulkan API version, while the runtime-enumeration version is the OpenXR extension
revision.

GLES instance and session lines are recorded after successful creation. Stereo projection becomes
active evidence after both eyes pass readback for all 30 frames and the three swapchain images rotate.
These records describe the probe run. It tears down its session before publishing the report.
The separate-package OpenXR client probe remains the check for an external loader and RuntimeBroker.

GLES swapchain allocation restores the client's previous texture binding on the active texture unit.
Teardown releases swapchain images and the compositor framebuffer in the EGL context recorded at
session creation. When teardown starts on a thread without that context current, EndXR temporarily
binds it for cleanup and restores the thread's previous EGL binding. The session's last rendering
surfaces are a fallback for EGL contexts that require a surface. If teardown cannot bind its context,
the call returns a runtime failure and retains the handle so the caller can retry.

The Sandbox probe checks that allocating its swapchain preserves a client texture binding. It then
detaches its EGL context before teardown, checks that teardown leaves it detached and rebinds it to
verify the swapchain textures were deleted.

The standalone probe reruns the official Khronos loader when its Android Activity returns from the
stopped state. Each foreground run opens and closes its own probe session. Within a run that submits
a stereo projection, it then replaces its EGL pbuffer and attempts another stereo submission using
the same context, session and swapchain. `external_surface_recovery` records this separate result.
An Android image without an active OpenXR runtime can exercise the Activity restart and loader
initialization. The stereo surface-replacement check requires an active runtime.

## Important limitations

EndXR does not currently provide:

- Verified active-runtime selection through RuntimeBroker on the target physical phone.
- Verified third-party game GLES session, swapchain and rendered-frame interoperability on the Redmi Note 13 4G.
- 6DoF positional tracking.
- Independently measured metric 6DoF hand/controller tracking. `XR_EXT_hand_tracking` and partial `XR_EXT_hand_interaction` paths are implemented, but continuous delivery to a third-party game and compatibility on the target phone have not been verified. Joint, pinch and poke poses are camera-derived estimates, not independently tracked metric poses.
- Haptic output transport.
- Global Android gamepad capture while another application owns focus, or system-wide input injection into unrelated apps.
- Meta/Oculus Android runtime services required by many Quest-only APKs.
- Universal Quest APK compatibility.

A successful `xrCreateInstance` will still not mean that a particular game is playable. Each title must be checked for required runtime extensions, input APIs, native ABI, graphics backend and vendor services.

## Milestones

1. **Native lifecycle and phone GLES scene** — implemented and covered by CI tests.
2. **Minimal OpenXR runtime bootstrap and projection** — implemented and exercised in-process on the Sandbox surface; emulator diagnostics cover 30 consecutive projection frames.
3. **Android service discovery** — exported service and library visibility from a separate package are covered by emulator instrumentation.
4. **Official Khronos loader integration** — the separate-package probe initializes the official loader in CI and records the result. Active-runtime selection must be confirmed on a device with a usable RuntimeBroker.
5. **OpenXR Action API surface** — initial core action, path, attach, sync and state-query entry points are implemented and host-tested.
6. **Sandbox input bridge** — left/right MediaPipe pinch/power-grip samples, estimated palm poses and 26-joint hand samples are mapped to the Android IPC snapshot. Estimated poses/joints are not marked `TRACKED`.
7. **Cross-process input IPC** — snapshot provider and native runtime polling are implemented. Signature-level default read access is enforced; one-package, read-only URI grants include explicit confirmation, signer binding, startup reconciliation and revocation. External-game query and continuous physical-device input still need testing.
8. **OpenXR hand input** — `XR_EXT_hand_tracking` tracker lifecycle plus partial `XR_EXT_hand_interaction` pinch/grasp/readiness and grip/pinch/poke/aim pose mappings are implemented natively; values and poses remain camera-derived estimates and external-app/device behavior remains unverified.
9. **6DoF position tracking** — not implemented; camera-derived hand joints do not establish room-scale positional tracking.
10. **Third-party session/frame interoperability** — not yet verified on the target phone.
11. **Game-by-game APK support** — not yet verified.

## Performance target

The initial target is 20–30 FPS on the Redmi Note 13 4G. This is a goal, not a measured result. Resolution, rendering quality, camera workload and thermal throttling must be evaluated on the physical device before making a performance claim.

## Rules for future changes

- Do not reintroduce Monado as a required dependency.
- Do not call the current minimal implementation a complete or conformant OpenXR runtime.
- Do not describe estimated palm poses as true tracked 6DoF controllers.
- Do not treat provider visibility as proof of continuous external-game input.
- Do not treat service discovery as proof of active-runtime selection.
- Keep the working Sandbox and MediaPipe paths intact.
- Report service discovery, RuntimeBroker selection, instance creation, session creation, swapchain operations and frame rendering as separate checkpoints.
- Prefer measurable milestones: native tests, APK build, emulator smoke test, then a clearly identified physical-device test.


## Camera lens privacy default

All QuestPhoneXR hand-tracking entry points share `HandCameraPreference`. The rear camera is the default, including Sandbox, diagnostics and the persistent EndXR foreground service. The front camera is selected only after the user enables **Разрешить фронтальную камеру** in Sandbox settings. The choice is stored in app preferences and reused by service restarts; it is never inferred from camera availability. If the requested front lens is unavailable, the app stays on the rear lens. If the rear lens is unavailable, camera startup fails rather than silently enabling the front camera.


## Managed Quest APK launch and in-app Game Host status (2026-12-02)

NextVRera's Game Library now acts as the in-app control center for managed third-party launches. The library reads the app-owned EndXR runtime-event provider when it resumes and displays the most recent authorized game's package, instance/session lifecycle, successful projection-composition count, last event age, runtime PID, and the first/last trace stages when available. This is evidence from the actual third-party process, not a synthetic Sandbox result.

The frame counter is intentionally described as successful EndXR projection composition: the native runtime has validated the two eye swapchain images and completed its GLES blit into the game's current EGL draw surface before emitting the periodic \`xr_end_frame\` event. It does **not** prove Android display scan-out, optical stereo correctness, or a playable game. A stale event while the session is marked running is reported as a stalled/unknown frame flow rather than silently treated as active rendering.

The APK still runs as its own Android application/process. NextVRera can initiate and supervise the launch, grant package-scoped EndXR input/lifecycle access after explicit confirmation, and show session evidence on return; it cannot re-parent an arbitrary third-party Quest Activity into its own Activity. Android's Activity Embedding API is restricted to activities in the host task and same process, so it is not a general foreign-APK embedding mechanism. A true single-window presentation would require a separately engineered capture/compositor path or OS-level privileges and is not claimed by this patch.

The managed launch report records a telemetry sequence before requesting the Android Activity.
`endxr_capture_status=CAUGHT` requires a new instance lifecycle event attributed to the selected
package after that sequence. `endxr_capture_stage` distinguishes a new instance, session creation,
session start and successful projection composition. Fresh trace lines and events from a previously
observed instance are reported separately. An absent event leaves capture unconfirmed.

The launch dialog can save a ZIP with the complete captured report in `launch-report.txt`.
When per-launch detailed trace was collected, the same ZIP also includes `openxr-trace.jsonl`.
The export uses Android's file picker and preserves the consent and event retention of the
underlying report.

The static launch report also records the imported APK hash and its predicted target ABI. When the
installed version matches the imported version code, the package manager's native library directory
supplies ABI evidence. Otherwise the analyzer uses the device preference and the inspected APK.
OpenXR evidence known only for a different ABI cannot qualify the target for managed OpenXR launch.
A same-ABI VrApi import/export match describes the APK's link contract. Runtime behavior still
requires a device launch.

The launch report compares the imported archive hash with the installed base APK. A known mismatch
blocks managed EndXR launch. An ordinary Android launch can still open the installed build and
reports the mismatch. If either hash is unavailable, the report says so. A matching base hash does
not verify installed split APKs. NextVRera checks the package snapshot again after reading its hash
and stops the launch if Android changed the installation during the check.

The Game Host panel is read-only and does not auto-grant permissions, start the camera, alter the selected camera, or change runtime selection. Ordinary launch remains separate from the managed EndXR preflight. Existing MediaPipe, FP16, and INT8 tracking routes are untouched.


## Legacy Oculus Unity XR classification (2026-12-02)

The OpenSaberVR-Quest source project is an older Unity Android Quest build: its checked-in project version is Unity 2019.2.4f1, its Packages/manifest.json includes com.unity.xr.oculus.android 1.38.3 and com.unity.xr.openvr.standalone 1.0.5, its ProjectSettings/ProjectSettings.asset enables Oculus for Android, and the Assets/Oculus tree contains OVRManager, OVRPlugin, OVRCameraRig and OVRInput. The project manifest does not list com.unity.xr.openxr. This is strong static evidence for the legacy Oculus Unity XR route, not proof of the exact native call path inside a particular installed APK.

The APK analyzer now classifies libOVRPlugin.so, OVRPlugin AAR/DLL artifacts and selected OVR wrapper/native markers as legacy Oculus Unity XR evidence. It does not treat these as Khronos OpenXR calls. When an APK bundles both an OpenXR loader and OVRPlugin markers, the analyzer retains an OpenXR candidate route but emits a hybrid-provider warning: only runtime telemetry can establish which Unity provider the game actually selected. A legacy-only OVRPlugin build is not sent through the EndXR OpenXR preflight.

This classification is diagnostic only. It does not implement VrApi/OVRPlugin compatibility. To run this old Unity build without rebuilding it, NextVRera would need a separate, substantial OVRPlugin/VrApi compatibility layer (including display lifecycle, tracking, input and native graphics interop). Alternatively, the game would need a source-level rebuild using Khronos OpenXR. Neither path is claimed complete here.


### Companion legacy Oculus runtime libraries

The analyzer also treats ELF string-table references to libvrapi.so and libvrintegrationloader.so as legacy Oculus runtime dependencies. The latter is a companion integration library used alongside VrApi by some Unity/Oculus builds. This helps identify a legacy client even when these are system DT_NEEDED dependencies and are not packaged as APK files themselves. The signal remains static evidence only; it does not prove which native entry points are called at runtime.


## XR Shell home and task return flow (2026-12-03)

NextVRera now starts in a dedicated **XR Shell** Activity. It is the app-owned home/control surface for the Game Library, imported Quest APK manager, Sandbox, hand/controller diagnostics and the secondary mode selector. The home screen reads the existing EndXR session event provider and shows the latest authorized caller package, session phase, runtime PID, projection-composition count and event age. The shell can offer a relaunch shortcut for the most recently observed package only when Android exposes a launcher Activity for that installed package.

A managed Quest APK continues to execute in its own Android process and task. The shell does not re-parent a third-party Activity, mirror a foreign window, capture the game's framebuffer or draw a system overlay above it. The launch flow relies on Android task navigation: NextVRera remains underneath the launched game's task and is available again when Android returns to the previous task. An in-game NextVRera overlay and true same-window composition remain separate future engineering work requiring an explicit graphics-capture/compositor or privileged platform path.

The shell's return/relaunch action is user-triggered. It never force-stops the game, grants runtime permissions, enables the camera, changes camera selection, or changes the active OpenXR provider. The imported APK manager remains responsible for APK installation/version checks and the existing explicit EndXR launch preflight. Existing MediaPipe, FP16 and INT8 tracking paths are unchanged.

When the APK manager is opened from the Shell, it receives an explicit return-to-shell navigation flag and labels its back action accordingly. After a game returns and the user dismisses the launch diagnostic, the manager finishes so Android reveals the Shell beneath it. When APK management is opened from Game Library, no such flag is set; the manager keeps its library parent and does not unexpectedly redirect home.

The APK manager report now separates accepted Android dispatch, the manager's own pause/stop/resume timing, and independently confirmed EndXR lifecycle. A prompt return with no new EndXR event narrows the observed outcome, but does not distinguish an early Unity exit from a different/unreached XR provider. No foreign process exit reason or Unity log is inferred.

If NextVRera starts camera tracking only for a managed launch, that service remains available while the external app is foreground and stops when the launcher resumes or the launch is canceled. It is not automatically restarted after Android kills the service. An already-running, explicitly enabled background tracker remains under its existing controls. The service rejects live setting updates without camera permission and stops if that permission is revoked. This does not change lens selection.

Imported APK cards keep only the structured result of the last attempt for that import. Installation/version, Android dispatch, verified EndXR session, compositor output, and input permission stay separate. The copyable summary omits private trace and input data. Visible stereo and actual use of input still need a user check.

| Phone test (Redmi Note 13 4G, 2026-12-12) | Observed | Not established |
| --- | --- | --- |
| BoredSaber 0.7.67 | EndXR reported composition; the tester saw the stereo menu and head movement. Later saber movement was visible but lagged and jumped. | Sustained playability and smooth two-hand tracking. |
| Baldi’s Basics VR 1.02 | Android accepted launch; the tester reported a return to the launcher. No fresh package-scoped EndXR event was present in that report. | Which provider Unity chose, why the game returned, and whether it opened an XR session. |

On every Shell resume, its home ScrollView returns to the top. This keeps the home actions immediately visible after returning from the secondary Mode Selector, APK management, or a third-party game task; it does not change task ownership or launch behavior.

The emulator navigation smoke test now treats the stable accessibility description nextvrera:quest-apk-import as the contract for the APK import action, rather than coupling the test to a Russian display label that may be revised.



## Game hand-pose timing

With detailed per-game tracing enabled, launch ZIPs include timing windows in the OpenXR trace.
The IPC worker reuses one Java attachment for the whole instance, rather than attaching
and detaching on each snapshot read. `ipc_work_mean_us` and `ipc_work_max_us`
separate snapshot work from the interval between worker polls. `one_new` / `two_new`
count distinct producer publications with one / two hands; corresponding gap fields
only compare adjacent publications of the same hand count, excluding loss boundaries.
These are transport measures, not game frame rate.

Use `end_boot_ms` from the same runtime instance to pair the `INPUT_IPC` and
`INPUT_POSE` windows. The worker targets one second and records the actual elapsed
duration (`window_ms` / `win`, both in milliseconds). A short shutdown window is
marked `partial=1`; it should not be compared as if it were a full second. Zero
`l_reads` / `r_reads` means no attributable action-space reads in that window,
not zero latency. An absent event is missing evidence, not an empty window.

The `INPUT_POSE` version 2 fields start with `l_` or `r_` for the two hands:
- `new` counts newly read publications, `repeat` counts reuse of the same timestamp,
  and `order` counts older timestamps. Grip and aim may both read the same pose.
- `pub_avg` / `pub_max` measure store publication → successful game pose return.
- `in_pre` measures accepted MediaPipe analyzer ingress → store publication
  (including the encoder and handoff). `in_avg` / `in_max` measure that **same
  sample's** analyzer ingress → game return, with `in_n` reporting coverage.
  These are per-read measurements, not per-new-frame percentiles.
- `-1` denotes a missing latency measurement; it is not the measured value 0 ms.

MediaPipe ingress is sampled on the Android elapsed-realtime clock when the
analyzer accepts a frame. It is **not the sensor exposure timestamp**, so
camera queue and exposure time are not measured. Other providers may omit
ingress timing; do not reconstruct it by adding a provider's maximum to an IPC
or game average. The provider pipeline duration already exported in `INPUT_IPC`
covers the provider's own processing scope and is available only with
`pipeline_samples>0`. Use compositor projection frame counts for render rate
and distinct publications per real reporting interval for hand rate. These
diagnostics expose no coordinates, images, or per-frame timestamps.
