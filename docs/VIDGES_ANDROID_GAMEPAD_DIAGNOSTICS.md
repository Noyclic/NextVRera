# VIDGES YZC-05 / Android gamepad and IMU diagnostics

Open **Тест джойстика · VIDGES / Bluetooth** from the NextVRera game library while both controllers are paired.

## Test procedure
1. Pair the left and right controllers separately in Android Bluetooth settings.
2. Open the diagnostic screen and confirm that two distinct gamepad/joystick devices are listed.
3. Move one stick at a time through its full range; observe the live axis names and values.
4. Slowly tilt and rotate one controller at a time around all three physical axes, then repeat with the second controller.
5. Press and release every button and trigger. The report records Android keyCode, scanCode, action, repeat count, meta state, flags, source and device ID.
6. Copy the report and share it for analysis.

## What this screen can establish
- Whether Android exposes each controller as an InputDevice with gamepad/joystick sources.
- The Android device ID, descriptor, vendor/product IDs and declared motion ranges.
- The Android-visible key and motion events, including scanCode for keys that arrive as KEYCODE_UNKNOWN.
- Whether a candidate axis is not declared by Android, declared but not observed in an event yet, or has an actual observed value.
- The age of the latest motion event per controller.

## Six-axis IMU interpretation
The user reports that each VIDGES controller has a 3-axis accelerometer and a 3-axis gyroscope. The exact chip (LSM6DS3 or compatible/other) is not confirmed. The diagnostic checks Android MotionEvent candidates X/Y/Z and RX/RY/RZ, but these names do not prove physical accelerometer/gyro semantics. Some axes may belong to sticks or triggers; controlled physical movement is required to identify them.

- `NOT_DECLARED_BY_ANDROID`: the public InputDevice descriptor does not list the axis.
- `DECLARED_NO_EVENT_YET`: Android lists the axis, but this Activity has not yet received a MotionEvent containing it.
- A numeric value: Android delivered an event with that axis value.

Absence from Android InputDevice does **not** prove the controller lacks an IMU. Android SensorManager generally enumerates sensors exposed by the phone, not arbitrary sensors embedded in Bluetooth HID gamepads.

## Important limits and next protocol step
This screen reads Android's public `KeyEvent` and `MotionEvent` surfaces. It is not a raw Bluetooth/HCI sniffer and cannot inspect vendor-specific HID reports that Android's input stack does not expose. If IMU values are absent here, the next investigation is the controller's HID report descriptor and vendor-specific reports, using a separately authorized Bluetooth/HID capture or protocol-analysis setup. No chip identity, raw packet access, IMU support, or decoded orientation is claimed until observed evidence exists.

The diagnostic is read-only: it does not pair/unpair devices, alter system Bluetooth settings, enable cameras, or transmit controller data to a server.
