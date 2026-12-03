# OpenSaberVR Quest — Oculus Unity / VrApi compatibility profile

## Scope and evidence level

This profile describes the public source project `mstritt/OpenSaberVR-Quest` and the checked-in Unity Oculus dependency it selects. It is **source-package ELF evidence**, not a direct parse of the separately checked-in `builds/opensabervr.apk` (about 87.2 MB; the GitHub file endpoint used in this audit did not return its bytes). The AAR below is the exact upstream archive stored by that same repository; a rebuilt or separately distributed APK may differ.

No proprietary library is copied into NextVRera, no APK is patched, and none of these libraries is loaded or executed by the audit.

## Unity and plugin selection

| Item | Observed value |
| --- | --- |
| Unity editor version | `2019.2.4f1` |
| `com.unity.xr.oculus.android` | `1.38.3` |
| `com.unity.xr.openvr.standalone` | `1.0.5` |
| `com.unity.xr.openxr` | Not declared in `Packages/manifest.json` |
| Managed OVRPlugin wrapper | `OVRP_1_41_0` / wrapper version 1.41.0 |
| DllImport module | `OVRPlugin`, Cdecl |
| Selected Unity AAR | `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar` |
| AndroidUniversal AAR importer metadata | Android enabled |
| Non-universal Android AAR importer metadata | Android disabled |

The Unity package manifest's Oculus package version and the managed/native OVRPlugin wrapper version are different (1.38.3 vs 1.41.0). Do not assume those version labels describe the same component.

The Unity player settings declare Oculus as an enabled Android VR device. `AndroidTargetArchitectures` is serialized as `5`; this document preserves that raw project value rather than guessing its enum/bitmask interpretation. The selected `AndroidUniversal` AAR itself does contain both ARM64 and ARMv7 libraries.

## Actual AAR contents and ELF dynamic contract

Upstream AAR: `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar`

- Git blob SHA: `b21f86ec985ca0976d1e292f57cb21c83d20fb34`
- Archive size: 1,131,616 bytes
- ZIP entries: 13
- Native variants in the archive:
  - `jni/arm64-v8a/libOVRPlugin.so`
  - `jni/arm64-v8a/libvrapi.so`
  - `jni/armeabi-v7a/libOVRPlugin.so`
  - `jni/armeabi-v7a/libvrapi.so`

Static ELF inspection found the following for both ABIs:

| Object | ELF class / machine | SONAME | DT_NEEDED |
| --- | --- | --- | --- |
| ARM64 `libOVRPlugin.so` | ELF64 / AArch64 (183) | Not declared | `libvrapi.so`, `libGLESv3.so`, `libEGL.so`, `liblog.so`, `libandroid.so`, `libmediandk.so`, `libm.so`, `libstdc++.so`, `libdl.so`, `libc.so` |
| ARMv7 `libOVRPlugin.so` | ELF32 / ARM (40) | Not declared | Same dependency family |
| ARM64 `libvrapi.so` | ELF64 / AArch64 (183) | `libvrapi.so` | `liblog.so`, `libstdc++.so`, `libc.so`, `libm.so`, `libdl.so` |
| ARMv7 `libvrapi.so` | ELF32 / ARM (40) | `libvrapi.so` | Same dependency family |

The bundled `libOVRPlugin.so` has **52 unique undefined `vrapi_*` imports**. This is the measured link-time dependency surface for the AAR's native OVRPlugin build, not a claim that every one of these calls is reached during a game session.

### Measured VrApi imports used by OVRPlugin

```text
vrapi_BeginFrame
vrapi_CreateAndroidSurfaceSwapChain2
vrapi_CreateSystemVulkan
vrapi_CreateTextureSwapChain3
vrapi_DestroyTextureSwapChain
vrapi_EnterVrMode
vrapi_EnumerateInputDevices
vrapi_GetBoundaryGeometry
vrapi_GetBoundaryOrientedBoundingBox
vrapi_GetBoundaryTriggerState
vrapi_GetBoundaryVisible
vrapi_GetCurrentInputState
vrapi_GetDeviceExtensionsVulkan
vrapi_GetInputDeviceCapabilities
vrapi_GetInputTrackingState
vrapi_GetInstanceExtensionsVulkan
vrapi_GetPredictedDisplayTime
vrapi_GetPredictedTracking2
vrapi_GetPropertyInt
vrapi_GetSystemPropertyFloat
vrapi_GetSystemPropertyFloatArray
vrapi_GetSystemPropertyInt
vrapi_GetSystemStatusFloat
vrapi_GetSystemStatusInt
vrapi_GetTextureSwapChainAndroidSurface
vrapi_GetTextureSwapChainBufferFoveationVulkan
vrapi_GetTextureSwapChainBufferVulkan
vrapi_GetTextureSwapChainHandle
vrapi_GetTextureSwapChainLength
vrapi_GetTimeInSeconds
vrapi_Initialize
vrapi_LeaveVrMode
vrapi_LocateTrackingSpace
vrapi_RecenterPose
vrapi_RequestBoundaryVisible
vrapi_SetClockLevels
vrapi_SetDisplayRefreshRate
vrapi_SetExtraLatencyMode
vrapi_SetHapticVibrationBuffer
vrapi_SetHapticVibrationSimple
vrapi_SetPerfThread
vrapi_SetPropertyFloat
vrapi_SetPropertyInt
vrapi_SetRemoteEmulation
vrapi_SetTextureSwapChainHandle
vrapi_SetTrackingSpace
vrapi_ShowSystemUI
vrapi_Shutdown
vrapi_SubmitFrame
vrapi_SubmitFrame2
vrapi_TestPointIsInBoundary
vrapi_WaitFrame
```

The companion `libvrapi.so` in the same AAR exposes 75 defined `vrapi_*` dynamic symbols. The two libraries are deliberately shipped together under the same ABI directory. NextVRera's ELF inspector now records externally visible global/weak `vrapi_*` exports as well as undefined imports, and the APK analyzer compares the consumer's imports with the same-ABI companion export set when both objects are present. In this packaging generation, the OVRPlugin dependency is therefore not an assumption about a Meta system library: the selected Unity AAR contains a matching `libvrapi.so` beside `libOVRPlugin.so`.

That finding refines the generic Android linker-namespace rule. A `libvrapi.so` stored **only inside NextVRera's own APK** does not satisfy a dependency in another app process. The OpenSaberVR AAR solves its own package-local dependency by shipping both libraries in the game package. Any replacement compatibility library would have to be resolved inside the target app's own loading boundary (or use a separately justified platform-level mechanism); merely placing a same-named library in NextVRera is insufficient.

## Game-facing functionality observed in the source

The game's custom scripts use the VRTK abstraction rather than scattering raw OVR calls throughout gameplay:

- The persistent scene includes `VRTK_SDKManager` with an Oculus `OVRCameraRig` setup.
- A game trigger script subscribes to VRTK controller trigger-pressed and trigger-released events.
- Saber collision code requests VRTK controller haptic pulses.
- VRTK's Oculus adapter reads controller connection/state, trigger and grip values, stick/touchpad axes, button/touch/near-touch state, controller velocity and haptic output.
- The Oculus headset adapter reads HMD identity/presence and node/eye motion data.
- The Oculus boundary adapter exposes optional boundary geometry, visibility and proximity tests.

This narrows the likely user-visible first profile to stereo/head pose, Touch-controller state, trigger/grip/stick/touch, and haptics. It does **not** make the 52-symbol VrApi import set optional at link time: a native `libOVRPlugin.so` with those undefined references still needs a compatible provider for its dependencies when loaded. Which imports are actually reached, and which graphics path is selected, require runtime evidence.

## Rendering and ABI implications

The packaged `libOVRPlugin.so` depends on EGL/GLES and NDK libraries and also imports Vulkan-related VrApi functions such as `vrapi_CreateSystemVulkan`, `vrapi_GetInstanceExtensionsVulkan`, `vrapi_GetDeviceExtensionsVulkan`, and Vulkan swapchain buffer accessors. The AAR alone does not prove that the OpenSaberVR APK uses only GLES. The Unity project's Android graphics API list is serialized as `m_APIs: 0b000000` with automatic selection disabled; this legacy value is not interpreted here as a positive GLES/Vulkan selection. The actual APK and runtime path still need direct verification.

Both ARM64 and ARMv7 OVRPlugin/VrApi pairs are included in the selected universal AAR. The actual APK's final native directory layout and ABI split were not verified in this source-only pass.

## Consequences for NextVRera / EndGVR

1. The target is not a vague system-provided `libvrapi.so` dependency: the selected upstream Oculus AAR bundles `libvrapi.so` with `libOVRPlugin.so`.
2. The first native compatibility contract to study is the **52 undefined VrApi imports of this exact OVRPlugin AAR**, plus the managed OVRPlugin wrapper functions the Unity package exposes.
3. The game-facing control profile is narrower than the complete SDK: head/eye pose, tracking origin, Touch controller discovery/state, analog controls, trigger events, and haptics are the first observable requirements.
4. Frame lifecycle and stereo submission remain the hard graphics boundary: `vrapi_WaitFrame`, `vrapi_GetPredictedDisplayTime`, `vrapi_BeginFrame`, `vrapi_SubmitFrame` / `vrapi_SubmitFrame2`, plus swapchain creation/ownership must be mapped coherently.
5. The AAR also includes Vulkan-related VrApi calls. Do not claim GLES-only compatibility until the actual player settings and APK runtime path confirm it.
6. The APK analyzer now classifies this package-local dependency as statically resolved only when it finds the consumer's `DT_NEEDED libvrapi.so`, a companion `libvrapi.so` in the same ABI directory, and exports for every parsed undefined `vrapi_*` import. Missing companions, unreadable export tables and unresolved symbol names are kept as distinct states; none is silently promoted to runtime failure or success. A replacement `libvrapi.so` cannot be placed only in NextVRera's APK and expected to resolve the separate game's `DT_NEEDED`. A package-local test would require an explicitly authorized test APK modification/re-signing workflow or a documented platform-level path. This PR does not perform APK repackaging or signature bypass.
7. No OVR/VrApi bridge is implemented by this profile. It is a measured source-package baseline and a basis for a narrow, independently implemented bridge plan.

## References

- [OpenSaberVR-Quest source repository](https://github.com/mstritt/OpenSaberVR-Quest)
- [OpenSaberVR OVRPlugin AAR path](https://github.com/mstritt/OpenSaberVR-Quest/tree/master/Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal)
- [Meta VrApi Fundamentals (deprecated)](https://developers.meta.com/horizon/documentation/native/android/mobile-vrapi/)
- [AOSP linker namespace documentation](https://source.android.com/docs/core/architecture/vndk/linker-namespace)
