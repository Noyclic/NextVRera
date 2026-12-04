# OpenSaberVR Quest — Oculus Unity / VrApi compatibility profile

## Scope and evidence level

This profile describes the public source project `mstritt/OpenSaberVR-Quest`. It is **Unity project and source-package evidence**, not a direct parse of the separately checked-in `builds/opensabervr.apk` (about 87.2 MB; its binary bytes were not retrieved in this audit). A critical importer correction was made on 2026-12-04: Unity enables the ordinary `Android/OVRPlugin.aar` and disables `AndroidUniversal/OVRPlugin.aar`. Therefore the detailed ELF tables and 52/75-symbol counts later in this document apply only to the disabled Universal reference AAR, not to the AAR selected by this project. The enabled Android AAR is a different, smaller archive and its ELF contents have **not** been parsed yet.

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
| Android AAR importer | `Assets/Oculus/VR/Plugins/1.41.0/Android/OVRPlugin.aar` — Android enabled |
| Android AAR Git blob / size | `62ef1fd821bdb2714b7dd4af712103984a23f533` / 550,862 bytes |
| AndroidUniversal AAR importer | `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar` — Android disabled |
| AndroidUniversal AAR Git blob / size | `b21f86ec985ca0976d1e292f57cb21c83d20fb34` / 1,131,616 bytes |
| Managed DllImport module | `OVRPlugin`, Cdecl |

The Unity package manifest's Oculus package version and the managed/native OVRPlugin wrapper version are different (1.38.3 vs 1.41.0). Do not assume those version labels describe the same component.

The Unity player settings declare Oculus as an enabled Android VR device. `AndroidTargetArchitectures` is serialized as `5`. Unity 2019.2 defines `ARMv7 = 1`, `ARM64 = 2` and `X86 = 4`, so this value means **ARMv7 + X86, with ARM64 excluded**. This interpretation is grounded in the [Unity 2019.2 PlayerSettingsAndroid binding source](https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs). The final APK's actual ABI folders still need direct APK inspection; serialized project settings alone do not prove the output package contents.

The selected ordinary Android AAR is the 550,862-byte archive listed above. Its binary contents have not yet been parsed. The 1,131,616-byte AndroidUniversal AAR contains both ARM64 and ARMv7 pairs, but its importer is disabled for Android in this project.

## Reference-only ELF contract — AndroidUniversal AAR (disabled for Android)

The following measurements are retained as a useful reference for this Oculus OVRPlugin 1.41.0 distribution, but **must not be treated as the selected Android plugin or the exact OpenSaberVR APK contract**.

Reference AAR: `Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal/OVRPlugin.aar` (Android importer disabled)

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

The **disabled Universal reference AAR** contains an `libOVRPlugin.so` with **52 unique undefined `vrapi_*` imports**. This is measured link-time evidence for that reference archive only, not for the active Android AAR or the distributed APK, and not a claim that every call is reached during a game session.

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

The companion `libvrapi.so` in this **disabled Universal reference AAR** exposes 75 defined `vrapi_*` dynamic symbols. The two reference libraries are shipped together under the same ABI directory. NextVRera's ELF inspector records externally visible global/weak `vrapi_*` exports as well as undefined imports, and the APK analyzer compares a consumer's imports with a same-ABI companion export set when both objects are found in an imported APK. This does **not** establish that the currently enabled ordinary Android AAR contains the same dependency pair or symbol set.

That finding refines the generic Android linker-namespace rule. A `libvrapi.so` stored **only inside NextVRera's own APK** does not satisfy a dependency in another app process. The disabled Universal reference AAR solves its own package-local dependency by shipping both libraries together. Whether the enabled ordinary Android AAR does the same remains NOT_VERIFIED. Any replacement compatibility library would have to be resolved inside the target app's own loading boundary (or use a separately justified platform-level mechanism); merely placing a same-named library in NextVRera is insufficient.

## Game-facing functionality observed in the source

The game's custom scripts use the VRTK abstraction rather than scattering raw OVR calls throughout gameplay:

- The persistent scene includes `VRTK_SDKManager` with an Oculus `OVRCameraRig` setup.
- A game trigger script subscribes to VRTK controller trigger-pressed and trigger-released events.
- Saber collision code requests VRTK controller haptic pulses.
- VRTK's Oculus adapter reads controller connection/state, trigger and grip values, stick/touchpad axes, button/touch/near-touch state, controller velocity and haptic output.
- The Oculus headset adapter reads HMD identity/presence and node/eye motion data.
- The Oculus boundary adapter exposes optional boundary geometry, visibility and proximity tests.

This narrows the likely user-visible first profile to stereo/head pose, Touch-controller state, trigger/grip/stick/touch, and haptics. The 52-symbol set is only a reference baseline from the disabled Universal AAR; do not assume it is the active Android AAR's import surface. The actual APK import set and which functions are reached require direct APK/runtime evidence.

## Rendering and ABI implications

The `libOVRPlugin.so` in the disabled Universal reference AAR depends on EGL/GLES and NDK libraries and also imports Vulkan-related VrApi functions such as `vrapi_CreateSystemVulkan`, `vrapi_GetInstanceExtensionsVulkan`, `vrapi_GetDeviceExtensionsVulkan`, and Vulkan swapchain buffer accessors. The AAR alone does not prove that the OpenSaberVR APK uses only GLES. The Unity project's Android graphics API list is serialized as `m_APIs: 0b000000` with automatic selection disabled; this legacy value is not interpreted here as a positive GLES/Vulkan selection. The actual APK and runtime path still need direct verification.

Both ARM64 and ARMv7 OVRPlugin/VrApi pairs were observed in the disabled Universal reference AAR. The ordinary Android AAR selected by Unity and the final APK's native directory layout/ABI split remain unverified.

## Consequences for NextVRera / EndGVR

1. The Unity project has an ordinary Android OVRPlugin AAR enabled and the AndroidUniversal AAR disabled. The enabled ordinary AAR is a different 550,862-byte Git object and has not been parsed yet; the disabled Universal AAR is reference-only.
2. Unity 2019.2's `AndroidTargetArchitectures: 5` means ARMv7 + X86 (ARMv7 bit 1 plus X86 bit 4), not ARM64. The final APK's actual ABI contents still need a direct package audit.
3. The 52 undefined imports and 75 companion exports below belong only to the disabled Universal reference AAR. Do not use that list as the selected Android plugin's ABI contract or begin exporting bridge symbols from it.
4. The first game-facing control profile still appears to be stereo/head pose, tracking origin, Touch-controller discovery/state, analog controls, trigger events and haptics based on managed source/VRTK adapters. Native import obligations remain unverified for the selected Android AAR.
5. Frame lifecycle and stereo submission remain the hard graphics boundary: `vrapi_WaitFrame`, `vrapi_GetPredictedDisplayTime`, `vrapi_BeginFrame`, `vrapi_SubmitFrame` / `vrapi_SubmitFrame2`, plus swapchain creation/ownership must be mapped coherently once the active binary is inspected.
6. The disabled Universal reference AAR includes Vulkan-related VrApi calls. Do not claim GLES-only compatibility until the active Android AAR and actual APK graphics path are audited.
7. The APK analyzer now classifies a package-local dependency statically only when it finds the consumer's `DT_NEEDED libvrapi.so`, a companion `libvrapi.so` in the same ABI directory, and exports for parsed undefined imports. Missing companions, unreadable export tables and unresolved symbols remain separate states, not proven runtime failures or successes.
8. A `libvrapi.so` placed only inside NextVRera's APK cannot be assumed to resolve another app's `DT_NEEDED`. No APK repackaging, signature bypass, proprietary binary copying or OVR/VrApi bridge is implemented in this profile.

## References

- [OpenSaberVR-Quest source repository](https://github.com/mstritt/OpenSaberVR-Quest)
- [Selected ordinary Android OVRPlugin AAR path](https://github.com/mstritt/OpenSaberVR-Quest/tree/master/Assets/Oculus/VR/Plugins/1.41.0/Android)
- [Disabled AndroidUniversal reference AAR path](https://github.com/mstritt/OpenSaberVR-Quest/tree/master/Assets/Oculus/VR/Plugins/1.41.0/AndroidUniversal)
- [Unity 2019.2 AndroidArchitecture enum](https://github.com/Unity-Technologies/UnityCsReference/blob/2019.2/Editor/Mono/PlayerSettingsAndroid.bindings.cs)
- [Meta VrApi Fundamentals (deprecated)](https://developers.meta.com/horizon/documentation/native/android/mobile-vrapi/)
- [AOSP linker namespace documentation](https://source.android.com/docs/core/architecture/vndk/linker-namespace)
