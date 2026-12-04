# NextVRera LiteRT HTP Probe

This is an isolated diagnostic APK. It does not activate or modify the NextVRera
hand tracker and does not change the MediaPipe default.

## Test a locally exported INT8 model

1. Export an INT8 `.tflite` artifact from the RTMPose exporter workflow.
2. Copy the artifact to the Android device.
3. Open this probe APK, press **ПРОВЕРИТЬ СОБСТВЕННЫЙ INT8 .TFLITE**, then
   choose the exported model with the Android file picker.
4. The APK copies the file into private app storage, enforces a 128 MiB cap,
   verifies the TFLite FlatBuffer identifier `TFL3`, computes SHA-256, and
   checks the digest again before running it.
5. Press **ЗАПУСТИТЬ QNN HTP ПРОВЕРКУ** and then **КОПИРОВАТЬ ДИАГНОСТИКУ**.

The importer does not request broad storage permission, overwrite the two pinned
Qualcomm reference models, or upload the selected model anywhere. Re-import
replaces only the previously selected model in this isolated probe's private
directory.

## What the result does and does not prove

The diagnostic requests the Qualcomm QNN HTP delegate and disables NNAPI and
XNNPACK. It feeds deterministic zero-filled input buffers to the selected
model and reports tensor metadata plus warm-up/median/P95 latency.

A successful invocation is **not** proof that every operator ran on HTP:
LiteRT may partition unsupported operations to builtin CPU kernels. The report
therefore keeps placement as `HTP_REQUESTED_PLACEMENT_NOT_VERIFIED` and
execution evidence as `SYNTHETIC_ZERO_INPUTS_INVOKED`. It does not test camera
frames, 21-point landmark accuracy, sustained tracking FPS, thermals or
end-to-end hand latency. Those remain separate validation gates.
