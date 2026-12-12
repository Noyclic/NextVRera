# NextVRera

**English** · [Русский](README.ru.md) · [Español](README.es.md)

<p align="center">
  <img src="docs/assets/nextvrera-hero.svg" alt="NextVRera and GVXRS, with a 3D visor and a phone showing a stereo preview" width="100%" />
</p>

<p align="center"><strong>Phone-first VR for Android.</strong><br>
A stereo playground, camera-based hand tracking, and an experimental OpenXR runtime.</p>

<p align="center">
  <a href="#quick-start"><strong>Try NextVRera</strong></a> ·
  <a href="#what-works"><strong>What works</strong></a> ·
  <a href="#concept-gallery"><strong>Gallery</strong></a> ·
  <a href="#build-from-source"><strong>Build</strong></a> ·
  <a href="#documentation"><strong>Docs</strong></a> ·
  <a href="CHANGELOG.md"><strong>Changelog</strong></a>
</p>

> **First game milestone · 12 December 2026:** BoredSaber reached a stereo menu on a Redmi Note 13 4G, and the view responded to head rotation. A later test also moved the sabers with camera-tracked hands, but movement still lagged and jumped. This validates one setup, not full playability or general Quest compatibility.

## Quick start

1. **Get the test APK.** Open [Android CI](https://github.com/Noyclic/NextVRera/actions/workflows/android.yml), choose a recent successful run that offers a verified **`NextVRera-signed-test-apk`**, and extract the APK from the artifact ZIP.
2. **Try the Sandbox first.** In XR Shell, open **VR Sandbox** to test stereo rendering and camera-based hand input. A phone viewer is optional. If you have an existing test install, keep it in place when the app ID and signing certificate match. Don’t mix the signed test channel with ordinary debug APKs; export anything you need before uninstalling.
3. **Test external OpenXR separately.** Use the [external client probe guide](docs/OPENXR_LOADER_VALIDATION.md) to check runtime discovery and session creation before trying a game. The APK library can inspect a package and suggest a launch route, but an imported APK is not a compatibility result.

## What works

| Area | Status |
| --- | --- |
| **Sandbox** | In-app stereo scene, pinch interaction, and **Orbits**, a mini-game where you carry glowing orbs into a target ring. |
| **Hand tracking** | MediaPipe tracks up to two hands. The project estimates palm and finger poses from a camera image; it does not provide calibrated 6DoF controllers. |
| **GVXRS Mobile / EndXR** | Native Android OpenXR runtime with GLES stereo, an external loader probe, partial Actions support, and package-scoped input. Compatibility is tested one app at a time. |
| **LiteRT / QNN DSP** | Experimental, separate model probe. CPU and DSP comparisons are available for a compatible imported model; this is not yet a live hand-tracking replacement. |
| **GVXRS Link** | A PC host and separate Android client can display a generated stereo test pattern. Live game capture and wireless PCVR are not implemented. |
| **GVXRS Legacy** | Gear VR research with a host-tested lifecycle core. No VrApi shim or game compositor yet. |

## Concept gallery

| **01 / Stereo Sandbox** | **02 / Camera hand tracking** |
| --- | --- |
| [![A glowing Orbits sphere hovering in a stereo Sandbox scene](docs/assets/gallery/blender/sandbox-orbits.webp)](docs/assets/gallery/blender/sandbox-orbits.webp) | [![A violet 3D hand sculpture with tracking landmarks](docs/assets/gallery/blender/hand-landmarks.webp)](docs/assets/gallery/blender/hand-landmarks.webp) |
| **03 / Controller input** | **04 / OpenXR runtime** |
| [![Two controller silhouettes with sticks and button clusters](docs/assets/gallery/blender/controller-input.webp)](docs/assets/gallery/blender/controller-input.webp) | [![Three modules showing the XR app, loader and EndXR runtime](docs/assets/gallery/blender/openxr-flow.webp)](docs/assets/gallery/blender/openxr-flow.webp) |

Rendered in Blender from four editable 3D scenes. These are concepts, not screenshots of the Android app.

[**Download the Blender project**](docs/assets/gallery/blender/NextVRera-XR-Lab.blend?raw=true) · Cameras, lighting and models are included. Select any render to view it full-size.

<details>
<summary>View the original technical diagrams</summary>

[Stereo Sandbox](docs/assets/gallery/sandbox-orbits.svg) · [Hand landmarks](docs/assets/gallery/hand-landmarks.svg) · [Controller input](docs/assets/gallery/controller-input.svg) · [OpenXR flow](docs/assets/gallery/openxr-flow.svg)

[Previous cinematic gallery](docs/assets/gallery/sandbox-orbits.webp) · [Hand tracking](docs/assets/gallery/hand-landmarks.webp) · [Controllers](docs/assets/gallery/controller-input.webp) · [Runtime](docs/assets/gallery/openxr-flow.webp)

</details>

## Build from source

**Toolchain:** JDK 17 · Gradle 8.13 · Android SDK 36 · NDK 27.2.12479018 · CMake 3.22.1. The main app requires **Android 10 / API 29 or newer**. Use a physical phone for camera, sensors, sustained performance, and real-game tests.

Open the repository in Android Studio and sync Gradle, or run the commands below with Gradle installed. The wrapper JAR is not included.

```bash
gradle --no-daemon :app:assembleDebug :runtime-client-probe:assembleDebug
```

Debug APKs are generated under each module’s `build/outputs/apk/debug/` directory. **Android CI** runs native and JVM tests and Android 15 emulator smoke tests. Emulator success does not verify physical-phone tracking, frame rate, or game compatibility. Signed artifacts are verified separately from the emulator’s debug APKs.

## Documentation

| I want to… | Read |
| --- | --- |
| Understand the components | [Architecture](docs/ARCHITECTURE.md) |
| Track runtime progress or debug an XR session | [GVXRS Mobile implementation and limits](docs/ENDXR_RUNTIME.md) · [Loader validation](docs/OPENXR_LOADER_VALIDATION.md) |
| Diagnose an APK or check input permissions | [Device compatibility](docs/DEVICE_COMPATIBILITY.md) · [Cross-process input security](docs/IPC_SECURITY.md) |
| Try the PC-to-phone preview | [Android client setup](endvr-client/README.md) · [GVXRS Link design](docs/ENDVR_STREAMING_DESIGN.md) |
| Explore the Gear VR work | [GVXRS Legacy design](docs/ENDGVR_LEGACY_DESIGN.md) |

<details>
<summary>Project names and licensing</summary>

**NextVRera** is the Android app. **GVXRS Core** is the shared platform layer for tracking contracts and diagnostics. The app ID `com.noyclic.questphonexr` and the runtime library name `libendxr_openxr.so` are unchanged for compatibility.

NextVRera project source is licensed under the MIT License unless a file or third-party dependency specifies otherwise. Third-party libraries, SDKs, game code, assets, and models retain their own licenses.

</details>
