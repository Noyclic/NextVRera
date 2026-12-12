# NextVRera

**NextVRera is an Android XR project that explores what a regular smartphone can do in virtual reality.**

<p align="center">
  <img src="docs/assets/nextvrera-hero.svg" alt="NextVRera branded virtual reality platform illustration" width="100%" />
</p>

The long-term idea is simple: use an Android phone as the XR device, run lightweight VR experiences directly on it, and build an OpenXR runtime that can gradually support more demanding applications.

The Android OpenXR runtime is branded **GVXRS Mobile**. **GVXRS Link** is the PC-to-phone streaming track. Its EV-0 slice can send a generated stereo test pattern from the PC host to a standalone Android preview client; real game capture, low-latency codec transport and live tracking are not implemented yet.

> **Current stage:** an early, actively developed prototype. The native runtime, Sandbox, input bridge and Android test pipeline are in place, but real third-party game compatibility has not yet been demonstrated on a physical phone.

## GVXRS runtime family

- **GVXRS Mobile** — Android OpenXR runtime.
- **GVXRS Legacy** — Gear VR compatibility research; the isolated C++ lifecycle core is host-tested, but no VrApi shim or compositor exists yet.
- **GVXRS Link** — PC-to-phone VR streaming and host integration.
- **GVXRS Core** — shared tracking contracts, diagnostics and common platform services.

NextVRera is the main application. The Android package ID and Kotlin package remain `com.noyclic.questphonexr` for now so the branding change does not break app identity, IPC permissions or runtime discovery. Historical native identifiers such as `libendxr_openxr.so` also remain unchanged in this pass.

## What NextVRera is working towards

- **Phone-based VR:** use a smartphone viewer such as VR Shinecon to view a stereoscopic scene.
- **Hand tracking:** use the phone camera and MediaPipe to detect hands and gestures.
- **OpenXR:** provide an Android runtime foundation through the native GVXRS Mobile implementation.
- **Game experiments:** investigate which Android and Quest-oriented applications can be adapted, and which require deeper changes.
- **GVXRS Link:** an early PC host, SteamVR virtual-HMD compile prototype and separate Android generated-frame preview client. Actual game capture and wireless PCVR are still future milestones.

A Meta Quest headset is not required for the phone-based development path.

## What works today

The repository contains several working foundations:

| Area | Current state |
| --- | --- |
| Android application and game library | Implemented |
| Sandbox and in-process stereo rendering | Implemented and covered by CI tests |
| CameraX and MediaPipe hand tracking | Implemented; physical-device performance still needs testing |
| Native GVXRS Mobile OpenXR bootstrap | Implemented and covered by native tests |
| OpenXR Actions and input API | Partial implementation |
| Separate-process runtime discovery probe | Implemented and exercised in Android emulator CI |
| Cross-process input snapshots | Implemented; package-scoped read-only grants are available; real-game input still needs device validation |
| Hand-pose estimates | Available as estimates, not tracked 6DoF controller poses |
| GVXRS Link phone preview | EV-0 generated MJPEG stereo test pattern can be received by the separate Android client; no desktop/SteamVR capture or live tracking return path yet |
| Runtime selection through Android RuntimeBroker | Not yet verified on the target phone |
| Third-party Quest game compatibility | Not yet demonstrated |

See [the GVXRS Mobile runtime status](docs/ENDXR_RUNTIME.md) for the detailed implementation notes and limitations.\n\nSee [the GVXRS Legacy design](docs/ENDGVR_LEGACY_DESIGN.md) for the current C++ foundation and Gear VR compatibility limits.

## Visual overview

These illustrations show the main systems being explored in NextVRera and the GVXRS family. They are conceptual diagrams, not screenshots of a finished runtime or proof of device compatibility.

<p align="center">
  <img src="docs/assets/sandbox.svg" alt="Concept illustration of the GVXRS Mobile Sandbox test scene" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/hand-tracking.svg" alt="Illustration of camera-based hand tracking landmarks" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/joycon-controls.svg" alt="Nintendo Switch Joy-Con input concept" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/openxr-flow.svg" alt="Simplified OpenXR application, loader and GVXRS Mobile runtime flow" width="100%" />
</p>

## Important: what this does not mean

NextVRera is **not yet a universal Quest APK launcher**.

An APK appearing in the library does not mean it can run in VR. Some applications are ordinary Android apps, some can be adapted or ported, and some depend on Meta/Oculus services or runtime features that this project does not provide.

The APK analyzer performs static inspection: it looks for engine and XR-related markers, checks device requirements, and suggests a likely route. It does not execute the APK or prove that the game is compatible.

Likewise, the current hand-pose output is an estimate derived from the camera image and MediaPipe landmarks. It must not be confused with calibrated, tracked 6DoF controllers or the OpenXR hand-tracking extension.

## Installing test updates

Use the verified `NextVRera-signed-test-apk` artifact from a successful Android
CI run. Keep the existing app installed when both packages have the same
application ID and signing certificate. A build installed with a different
debug key needs a one-time migration; export anything you need before deleting
it, because uninstalling removes local app data. Do not mix the signed test
channel with ordinary `QuestPhoneXR-debug-apk` builds.
The signed delivery artifacts are verified separately from the emulator's
Gradle debug builds.

## How the project is organized

- **Android app:** the user interface, library, Sandbox, camera and device diagnostics.
- **GVXRS Mobile native runtime:** the Android OpenXR runtime implementation and JNI/native code.
- **External client probe:** a separate Android package used to test runtime discovery and the official Khronos OpenXR loader outside the main app process.
- **PC tracking bridge:** an experimental path for sending head-orientation and hand-tracking telemetry to a PC. It is separate from GVXRS Link's video preview and is not proof of a complete headset.
- **GVXRS Link Android Client:** a separate phone app for displaying the generated stereo preview from the PC host. It does not require GVXRS Mobile RuntimeBroker.
- **GVXRS Link PC host/driver:** a synthetic MJPEG host and an early stationary SteamVR HMD registration prototype; no live game capture, phone pose ingestion or final VR compositor exists yet.

## Try the project

### Requirements

- Android Studio.
- JDK 17.
- Android SDK 36.
- Android NDK and CMake (the CI workflow currently uses NDK 27.2.12479018 and CMake 3.22.1).
- A physical Android phone for camera, sensor, hand-tracking and runtime-selection tests.

Open the repository root in Android Studio and sync the Gradle project. GitHub Actions provisions Gradle 8.13 for CI; the repository does not currently include the binary Gradle wrapper JAR.

### Build locally

With Gradle 8.13 installed and the Android SDK/NDK configured:

```bash
gradle --no-daemon :app:assembleDebug
gradle --no-daemon :runtime-client-probe:assembleDebug
```

The debug APKs are produced under each module's `build/outputs/apk/debug/` directory.

## Automated tests and downloads

GitHub Actions runs automatically on pushes and pull requests targeting `main`. The workflow:

1. Runs the native GVXRS Mobile core and OpenXR bootstrap tests.
2. Runs Kotlin/JVM unit tests.
3. Builds the main app and the separate external-client probe APK.
4. Checks that required native libraries and the MediaPipe model are packaged.
5. Starts an Android 15 emulator and runs navigation, Sandbox and external-loader smoke tests.
6. Uploads APKs, screenshots, logs and test reports as workflow artifacts.

You do not need to press **Run workflow** for the normal build and test pipeline: pushing a commit to `main` starts it automatically. A manual workflow-dispatch option also exists.

**Important:** an emulator test is not a substitute for testing the physical phone. The emulator cannot confirm camera tracking quality, thermal behaviour, sustained frame rate, vendor RuntimeBroker availability or compatibility with a real XR game.

To download a build, open [GitHub Actions](https://github.com/Noyclic/QuestPhoneXr/actions), select a successful run, and download the APK artifacts near the bottom of the run page. Artifacts are temporary and expire according to the retention period configured in the workflow.

## Next milestones

1. Verify GVXRS Mobile selection through a real Android RuntimeBroker on the target phone.
2. Test an external OpenXR client through instance creation, session creation, swapchain operations and frame submission.
3. Validate camera service stability, hand-pose quality and input latency on physical hardware.
4. Improve IPC access control and keep the runtime documentation aligned with the implementation.
5. Continue GVXRS Mobile interoperability work and test applications individually.
6. Continue GVXRS Link from the generated-frame phone preview to real low-latency video, PC capture, phone tracking return and SteamVR integration, with Linux as a first-class host.

## Documentation

- [GVXRS Mobile runtime: implementation and limitations](docs/ENDXR_RUNTIME.md)
- [Project architecture](docs/ARCHITECTURE.md)
- [External OpenXR loader test guide](docs/OPENXR_LOADER_VALIDATION.md)
- [GVXRS Mobile cross-process input IPC security](docs/IPC_SECURITY.md)
- [Device compatibility diagnostics](docs/DEVICE_COMPATIBILITY.md)
- [GVXRS Link Android client setup](endvr-client/README.md)
- [GVXRS Link streaming design and milestones](docs/ENDVR_STREAMING_DESIGN.md)\n- [GVXRS Legacy Gear VR design and milestones](docs/ENDGVR_LEGACY_DESIGN.md)

## Licensing

NextVRera project source is licensed under the MIT License unless a file or third-party dependency specifies otherwise. Third-party libraries, SDKs, game code, assets and models retain their own licenses.
