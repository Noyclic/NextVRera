# NextVRera LiteRT DSP Probe

A separate diagnostic APK for the pinned Qualcomm MediaPipe hand-detection models.

## Scope

- Downloads `HandDetector.tflite` and `HandLandmarkDetector.tflite` only after an explicit button press.
- Verifies exact file size and SHA-256 before installation and before running.
- Uses TensorFlow Lite Interpreter 2.17.0 with QNN Runtime and LiteRT Delegate 2.42.0 on `DSP_BACKEND`.
- Disables NNAPI and XNNPACK in the strict DSP path.
- Does not intentionally fall back to CPU/GPU.
- Reports tensor names, shapes, types, byte sizes, warm-up, sample count, min, median, p90, p95, max, mean and standard deviation.
- Provides a copyable report and user-triggered ZIP export.

## Separate reference control — not a fallback

The UI has a separate **CPU reference control · no delegate** action.

- It constructs a no-delegate TensorFlow Lite Interpreter.
- It disables NNAPI and XNNPACK.
- It runs the same pinned models with zero-filled inputs.
- It reports that result as `CPU_REFERENCE_CONTROL`, never as DSP.
- It is started only when the user explicitly taps its button.
- A strict QNN failure never launches the reference control automatically.

This control helps distinguish a model/TFLite parsing issue from a QNN-specific initialization or graph-preparation failure. It does not test detection quality and does not prove DSP compatibility.

## Android 12+ CDSP FastRPC visibility

The strict DSP path first attempts to load `libcdsprpc.so` in the app class-loader namespace. The isolated probe manifest requests this vendor library as optional using `<uses-native-library>`, so the APK remains installable when the OEM image does not expose CDSP FastRPC.

- If loading succeeds, the report records `qnn.fastrpc loadable=true` and the QNN test may continue.
- If loading fails, the probe stops before QNN delegate / Interpreter construction and records the linker error. It does not attempt a CPU/GPU fallback.
- Android's vendor public-library allowlist and OEM image policy still apply. The manifest declaration cannot expose a library that the device does not publish to third-party apps.

This check prevents a known FastRPC visibility failure from being mistaken for a model-graph failure. It does not prove that the DSP is operational or that operators are placed on it.

Reference: [AOSP native library namespaces](https://source.android.com/docs/core/permissions/namespaces_libraries).

## QNN delegate construction and profiling status

The strict DSP execution path uses Qualcomm's packaged Java `QnnDelegate` API directly:

- Configure `QnnDelegate.Options` with `DSP_BACKEND` and the verified app-private Hexagon skeleton directory.
- Add that delegate to the TensorFlow Lite `Interpreter.Options` and construct the Interpreter using the same Java integration pattern as the existing HTP Interpreter probe.
- NNAPI and XNNPACK remain disabled. There is no automatic GPU or CPU fallback.
- The native JNI component is limited to read-only library/symbol inspection. It does not construct a `TfLiteDelegate*`, call QNN profiler functions or cross an unverified native delegate ABI. The active inference path uses Qualcomm's packaged Java `QnnDelegate` wrapper only.

Per-op profiling is intentionally disabled in this execution path. The probe records the packaged Java API surface and native profiler-symbol inventory as read-only diagnostics, but it does not call profiler functions or claim that a profile was captured. This prioritizes a known Qualcomm Java delegate construction route over an unverified hand-built native delegate bridge.

A successful delegate constructor or Interpreter invocation is still not proof of DSP placement. Operator placement remains `NOT_VERIFIED` until a supported profile is captured, decoded and independently reviewed.

## Crash recovery

- Every diagnostic run writes an app-private, synchronously flushed journal under `noBackupFilesDir`.
- A previous report is archived before the next test session starts.
- The journal includes sequenced stage events, device ABI/SDK metadata, native library inventory, tensor signatures, latency statistics and complete catchable Java stack traces.
- On the next launch, the app queries Android `ApplicationExitInfo` for its own process history.
- Native crash records include status/signal, process, PSS/RSS, timestamp and the system description when available.
- On Android 12+ the system may provide a raw native tombstone protobuf for a native crash. The probe stores the raw bytes separately; it does not claim to decode them. OS trace data may be unavailable or rotated.

Reference: [Android ApplicationExitInfo](https://developer.android.com/reference/android/app/ApplicationExitInfo).

## Native library packaging and preflight

The ARM64 QNN host library and Hexagon DSP skeleton are handled as different payload types:
- `libQnnDsp.so` is checked in Android's `nativeLibraryDir` as an AArch64 ELF host library.
- Hexagon skeleton images (including `libQnnDspV66Skel.so`) are extracted directly from the APK's `lib/arm64-v8a/` entries into `noBackupFilesDir/qnn-dsp-skeletons/`.
- The extracted directory, not `nativeLibraryDir`, is passed to `QnnDelegate.Options.setSkelLibraryDir()`.
- Each extracted skeleton is checked as little-endian ELF32 / machine 164 (Hexagon) before the delegate is constructed.

This restores the directory handling used by the previously working Qualcomm DSP integration. Passing this preflight still does not prove that the phone's FastRPC loader accepts the skeleton, that the OEM firmware allows DSP execution, or that model operators are placed on DSP.

## Native library inventory

The probe inspects app-visible files in `nativeLibraryDir` and reads the ELF header class, endianness and machine ID. It distinguishes ARM, AArch64 and Hexagon identifiers but does not infer QNN compatibility from those fields.

An ARM64 host library is not a Hexagon DSP skeleton. Do not put an ELF32 Hexagon image into an ARM JNI directory or guess a QNN skeleton search path. Confirm exact QNN runtime/device compatibility and loader expectations before changing packaging.

## Diagnostic ZIP

The user-triggered ZIP includes the current report, device/environment summary, app-visible native library inventory, a manifest, up to 12 bounded raw native tombstone protobufs, and up to four recent bounded QNN profile files. Review the package before sharing: it may include build fingerprints, paths, native filenames and raw crash data.

## Important limits

The initial probe invokes each model with a zero-filled input tensor. A successful invocation proves model loading and delegate-backed invocation did not throw; it does **not** prove useful palm detection, correct preprocessing, ROI generation, landmark quality or two-hand tracking.

Operator placement remains `NOT_VERIFIED` until QNN instrumentation provides direct evidence. A successful delegate setup alone is not proof of full DSP placement.

No camera is opened. The probe does not alter MediaPipe, the main app or EndXR runtime state. It does not activate the standalone tracker.

## Device test

1. Build/install `litert-dsp-probe-debug.apk` on a supported Qualcomm device.
2. Tap **Download models** and wait for both SHA-256 checks.
3. Run **CPU reference control** as an explicitly separate diagnostic, when needed.
4. Run **Strict QNN DSP test** separately.
5. Copy the report or export the ZIP after any restart.
6. Compare the last durable stage with Android process-exit metadata.

A failure is a valid diagnostic result. Preserve evidence; do not silently retry with another backend.


## Known-good MobileNet DSP control

The existing strict DSP action now runs the same MobileNet V1 224 quantized model used by the earlier `feature/hardware-probe-apk` test before it checks the two hand models. The model is pinned to immutable Git revision `4207d29a88279998c4931ea33507dad9c62ecc63`, exact size `4,276,352` bytes and Git blob SHA-1 `437640b069407fc49dba3eb2c14753eb456567a9`.

The control uses the same deterministic byte pattern as the old hardware probe and runs 100 QNN DSP invocations. It is a runtime/backend control, not a hand-tracking model. The two currently pinned hand models remain FLOAT32 and are expected to be rejected before QNN delegate creation. The separate CPU reference action can run the same control model but is never used as an automatic fallback.

## Сравнение RTMPose-M Hand INT8 на Snapdragon 685

Этот сценарий проверяет **саму модель руки**, а не использует результат MobileNet
как доказательство. Подготовьте настоящий квантованный RTMPose-M Hand
по [документации экспортера](../tools/rtmpose-int8/README.md). Артефакты
`SMOKE_ONLY_NOT_FOR_RUNTIME` для этого теста не подходят.

1. Установите APK артефакта Actions **NextVRera-LiteRT-DSP-probe-apk**.
2. Нажмите **ВЫБРАТЬ RTMPOSE INT8 .TFLITE** и выберите нужный файл. Импорт
   локальный, до 64 МиБ, без широкого доступа к хранилищу. Копия хранится приватно
   и сверяется по SHA-256 перед каждым прогоном; скачивать контрольные модели не нужно.
3. Запустите **RTMPOSE INT8 · CPU ЭТАЛОН**, сохраните отчёт или ZIP, затем
   отдельно **RTMPOSE INT8 · QNN DSP**. Сравните только отчёты с одинаковым SHA-256
   и количеством итераций. В обоих то же синтетическое входное заполнение;
   режим CPU измеряет один поток без delegate, XNNPACK и NNAPI.
4. В DSP отчёте сравните этап, median/P95 и нативные свидетельства делегирования.
   Структура RTMPose проверяется до создания QNN delegate: один квантованный
   вход `[1,3,256,256]` и два выхода SimCC `[1,21,512]`; требуются
   корректные 8-битные параметры квантования. Опция DSP не запускает CPU при сбое.

Проверка не подтверждает качество landmarks, обработку живой камеры, итоговое
качество жестов, фактическое размещение каждого оператора или готовность
LiteRT Standalone в NextVRera. Импортированный файл не добавляется в ZIP.

### Один сравнительный прогон

Нажми **СРАВНИТЬ CPU И QNN DSP** после импорта. Пробник сначала завершает
CPU-прогон и сохраняет его отдельно; если CPU не завершился, QNN DSP в этом
сравнении не запускается. Если затем QNN завершит процесс нативным сбоем,
эталон CPU останется в журнале. Это не автоматический fallback.

В блоке `RTMPOSE_COMPARISON` сравнение считается сопоставимым только при
`timing_pair=COMPLETE`: совпадают SHA-256 байтов **загруженной модели** и
**синтетического входа**, одинаковы формы/квантование тензоров, разогрев и число
замеров. При несовпадении поле `timing_pair` называет причину. Отдельные timings
из неполной пары не считаются сравнением.

`cpu_actual_delegate=NONE` означает отдельный эталон CPU без делегата.
`dsp_requested_delegate=QNN_DSP` не значит, что работа действительно прошла
на DSP: если вызов завершился без независимого доказательства размещения,
`dsp_actual_delegate=UNVERIFIED`, и коэффициент ускорения не выводится.
Пробник не сохраняет входные тензоры или саму модель в ZIP.

**УДАЛИТЬ КОПИЮ ИЗ ПРОБНИКА** удаляет только приватную рабочую копию, не
исходный документ и не встроенные контрольные модели.
