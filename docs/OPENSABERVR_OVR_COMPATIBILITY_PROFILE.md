# OpenSaberVR Quest — Oculus Unity / VrApi compatibility profile

## Scope and evidence level

This profile describes the public source project `mstritt/OpenSaberVR-Quest`. It is **Unity project and source-package evidence**, not a direct parse of the separately checked-in `builds/opensabervr.apk` (about 87.2 MB; its binary bytes were not retrieved in this audit). The pinned Unity importer metadata selects `AndroidUniversal/OVRPlugin.aar` (`enabled: 1`) and disables the ordinary `Android/OVRPlugin.aar` (`enabled: 0`). The 52 undefined `vrapi_*` imports and 75 companion exports below are therefore measured against the selected source AAR. The final APK's actual native directory layout and executed runtime path remain unverified.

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
| Selected Android importer | `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar` — Android enabled |
| Selected AndroidUniversal AAR Git blob / size | `b21f86ec985ca0976d1e292f57cb21c83d20fb34` / 1,131,616 bytes |
| Ordinary Android AAR importer | `Assets/Oculus/VR/Plugins/1.41.0/Android/OVRPlugin.aar` — Android disabled |
| Ordinary Android AAR Git blob / size | `62ef1fd821bdb2714b7dd4af712103984a23f533` / 550,862 bytes |
The Unity package manifest's Oculus package version and the managed/native OVRPlugin wrapper version are different (1.38.3 vs 1.41.0). Do not assume those version labels describe the same component.

The Unity player settings declare Oculus as an enabled Android VR device. `AndroidTargetArchitectures` is serialized as `5`. Unity 2019.2 defines `ARMv7 = 1`, `ARM64 = 2` and `X86 = 4`, so this value means **ARMv7 + X86, with ARM64 excluded**. This interpretation is grounded in the [Unity 2019.2 PlayerSettingsAndroid binding source](https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs). The final APK's actual ABI folders still need direct APK inspection; serialized project settings alone do not prove the output package contents.

The selected AndroidUniversal AAR contains both ARM64 and ARMv7 OVRPlugin/VrApi pairs. The ordinary Android AAR is disabled in this project and is not the selected native plugin.

The source project's `AndroidTargetArchitectures: 5` decodes to ARMv7 + X86 (ARMv7 bit 1 plus X86 bit 4), with ARM64 excluded, using the [Unity 2019.2 AndroidArchitecture enum](https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs). The selected AAR's measured JNI entries include ARM64 and ARMv7 pairs but no x86 pair. This is a **potential ABI coverage mismatch** between project player settings and the native plugin archive, not proof that the final APK is broken: the final build may filter/omit a target, use another native object, or otherwise alter the package. Inspect the built APK's actual lib directories before selecting a bridge ABI.

## Selected AndroidUniversal AAR — ELF dynamic contract

The following measurements apply to the **Unity-selected AndroidUniversal AAR** pinned in this profile. They describe the upstream source package, not the separately distributed APK's final native directory layout or runtime behavior.

Selected AAR: `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar` (Android importer enabled)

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

The selected AndroidUniversal AAR contains an `libOVRPlugin.so` with **52 unique undefined `vrapi_*` imports**. This is measured link-time evidence for the selected Unity source AAR, not direct proof of which ABI variants ended up in the distributed APK or that every function is reached during a game session.

### Verified ELF symbol and dependency audit — 2026-12-04

A dedicated GitHub Actions workflow downloaded the exact AARs from the pinned upstream commit, checked Git blob SHA-1 and byte size, checked Unity Android importer flags, and inspected the contained ELF files with GNU `readelf`. It emitted JSON and Markdown artifacts only; no vendor binary was copied into NextVRera.

| AAR | Android importer | SHA-256 | Native variants |
| --- | --- | --- | --- |
| Selected AndroidUniversal | enabled | `833fc1c08b5792fb66db99a27b0ee695217f9978c82ceadb03ba700f75083bc2` | ARM64 and ARMv7 OVRPlugin/VrApi pairs |
| Ordinary Android | disabled | `edfb9c972ea782e4c9862b121ef2615e704352409f0a42228cdc8666c07b9404` | ARMv7 pair only |

The selected OVRPlugin ELF exports **407 global/weak `ovrp_*` symbols** and imports **52 undefined `vrapi_*` symbols**. The companion `libvrapi.so` exports **75 global/weak `vrapi_*` symbols**. The 52 imports resolve against the companion with **zero unresolved symbols** on both `arm64-v8a` and `armeabi-v7a`.

| ABI | Consumer | Imports | Companion exports | Unresolved | Static result |
| --- | --- | ---: | ---: | ---: | --- |
| `arm64-v8a` | `libOVRPlugin.so` → `libvrapi.so` | 52 | 75 | 0 | `RESOLVED_IN_APK` |
| `armeabi-v7a` | `libOVRPlugin.so` → `libvrapi.so` | 52 | 75 | 0 | `RESOLVED_IN_APK` |

This separates two ABI surfaces: the managed Unity OVRPlugin wrapper resolves into 407 `ovrp_*` exports already present in `libOVRPlugin.so`; the native linker dependency that a compatibility implementation must study is the **52-symbol `vrapi_*` import surface**. The count alone is not enough to implement it: each C ABI signature, struct layout, calling convention and lifecycle behavior must be checked against the matching public API/header contract.

The ordinary Android AAR is disabled and contains only an ARMv7 pair in the inspected archive. The selected AndroidUniversal AAR has ARM64 and ARMv7 pairs but no x86 JNI pair. Since Unity's project flags request ARMv7 + X86, this remains a possible x86 player coverage mismatch. It is not proof that the final distributed APK is broken: the APK may filter targets or package different native content. The final APK has not been retrieved or inspected.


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

The companion `libvrapi.so` in the selected AndroidUniversal AAR exposes 75 defined `vrapi_*` dynamic symbols. The OVRPlugin and VrApi libraries are shipped together under the same ABI directories. NextVRera's ELF inspector records externally visible global/weak `vrapi_*` exports as well as undefined imports, and the APK analyzer compares a consumer's imports with a same-ABI companion export set when both objects are found in an imported APK. This proves static source-AAR link compatibility for the measured ABI pairs; it does not prove which native variants the separately distributed APK includes or loads.

That finding refines the generic Android linker-namespace rule. A `libvrapi.so` stored **only inside NextVRera's own APK** does not satisfy a dependency in another app process. The selected AndroidUniversal AAR solves its source-package-local dependency by shipping both libraries together in each measured ABI folder. Any replacement compatibility library would have to be resolved inside the target app's own loading boundary (or use a separately justified platform-level mechanism); merely placing a same-named library in NextVRera is insufficient.

## Game-facing functionality observed in the source

The game's custom scripts use the VRTK abstraction rather than scattering raw OVR calls throughout gameplay:

- The persistent scene includes `VRTK_SDKManager` with an Oculus `OVRCameraRig` setup.
- A game trigger script subscribes to VRTK controller trigger-pressed and trigger-released events.
- Saber collision code requests VRTK controller haptic pulses.
- VRTK's Oculus adapter reads controller connection/state, trigger and grip values, stick/touchpad axes, button/touch/near-touch state, controller velocity and haptic output.
- The Oculus headset adapter reads HMD identity/presence and node/eye motion data.
- The Oculus boundary adapter exposes optional boundary geometry, visibility and proximity tests.

This narrows the likely user-visible first profile to stereo/head pose, Touch-controller state, trigger/grip/stick/touch, and haptics. The 52-symbol set is the selected source-AAR import baseline; the final APK's packaged ABI variants and which functions are reached still require direct APK/runtime evidence.

## Rendering and ABI implications

The selected `libOVRPlugin.so` depends on EGL/GLES and NDK libraries and also imports Vulkan-related VrApi functions such as `vrapi_CreateSystemVulkan`, `vrapi_GetInstanceExtensionsVulkan`, `vrapi_GetDeviceExtensionsVulkan`, and Vulkan swapchain buffer accessors. The AAR alone does not prove that the OpenSaberVR APK uses only GLES. The Unity project's Android graphics API list is serialized as `m_APIs: 0b000000` with automatic selection disabled; this legacy value is not interpreted here as a positive GLES/Vulkan selection. The actual APK and runtime path still need direct verification.

Both ARM64 and ARMv7 OVRPlugin/VrApi pairs were observed in the selected AndroidUniversal AAR. The final APK's actual native directory layout/ABI split remains unverified; compare it with the ARMv7 + X86 project target flags.

## Consequences for NextVRera / EndGVR

1. The selected Unity native plugin is the AndroidUniversal OVRPlugin 1.41.0 AAR; its importer metadata is enabled. The ordinary Android AAR is disabled.
2. The selected source AAR packages both `libOVRPlugin.so` and `libvrapi.so` under ARM64 and ARMv7. Its measured source link contract is 52 undefined `vrapi_*` imports and 75 defined companion exports.
3. Unity 2019.2's `AndroidTargetArchitectures: 5` means ARMv7 + X86 (ARMv7 bit 1 plus X86 bit 4), not ARM64. The selected AAR has no x86 native pair in the measured JNI entries, so the x86 player target needs direct final-APK validation.
4. The first game-facing control profile still appears to be stereo/head pose, tracking origin, Touch-controller discovery/state, analog controls, trigger events and haptics based on managed source/VRTK adapters. The 52 imports describe link-time obligations; they do not prove every call is reached.
5. Frame lifecycle and stereo submission remain the hard graphics boundary: `vrapi_WaitFrame`, `vrapi_GetPredictedDisplayTime`, `vrapi_BeginFrame`, `vrapi_SubmitFrame` / `vrapi_SubmitFrame2`, plus swapchain creation/ownership must be mapped coherently.
6. The selected AAR includes Vulkan-related VrApi calls. Do not claim GLES-only compatibility until the actual APK graphics path is audited.
7. The APK analyzer classifies a package-local dependency statically only when it finds the consumer's `DT_NEEDED libvrapi.so`, a companion `libvrapi.so` in the same ABI directory, and exports for parsed undefined imports. Missing companions, unreadable export tables and unresolved symbols remain separate states, not proven runtime failures or successes.
8. A `libvrapi.so` placed only inside NextVRera's APK cannot be assumed to resolve another app's `DT_NEEDED`. No APK repackaging, signature bypass, proprietary binary copying or OVR/VrApi bridge is implemented in this profile.

## References

- [OpenSaberVR-Quest source repository](https://github.com/mstritt/OpenSaberVR-Quest)
- [Selected AndroidUniversal OVRPlugin AAR path](https://github.com/mstritt/OpenSaberVR-Quest/tree/master/Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal)
- [Disabled ordinary Android AAR path](https://github.com/mstritt/OpenSaberVR-Quest/tree/master/Assets/Oculus/VR/Plugins/1.41.0/Android)
- [Unity 2019.2 AndroidArchitecture enum](https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs)
- [Meta VrApi Fundamentals (deprecated)](https://developers.meta.com/horizon/documentation/native/android/mobile-vrapi/)
- [AOSP linker namespace documentation](https://source.android.com/docs/core/architecture/vndk/linker-namespace)
