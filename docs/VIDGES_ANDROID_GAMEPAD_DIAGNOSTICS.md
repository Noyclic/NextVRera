# VIDGES YZC-05 / Android gamepad diagnostic

Open **Тест джойстика · VIDGES / Bluetooth** from the NextVRera game library while both controllers are paired.

## Test procedure
1. Pair the left and right controllers separately in Android Bluetooth settings.
2. Open the diagnostic screen and confirm that two distinct gamepad/joystick devices are listed.
3. Move one stick at a time through its full range; observe the live axis names and values.
4. Press and release every button and trigger; observe the key events and analog axes.
5. Repeat for the second controller.
6. Copy the report and share it for analysis.

## What this screen can establish
- Whether Android exposes each controller as an InputDevice with gamepad/joystick sources.
- The Android device ID, descriptor, vendor/product IDs, declared motion ranges and public key/axis events.
- Which controls Android actually delivers to a foreground Activity.

## Important limits
This is not a raw Bluetooth/HCI sniffer and does not decode proprietary controller packets. Android's SensorManager generally enumerates sensors exposed by the phone, not arbitrary IMUs embedded in Bluetooth HID gamepads. Therefore, a missing gyro/accelerometer reading here does **not** prove the VIDGES hardware lacks those sensors. Steam support on PC is evidence that a PC-side driver/protocol path can use motion controls, not proof that Android exposes the same data.

If the sticks/buttons are missing or mis-mapped, the report gives us the Android-visible names and axes to build a mapping layer. If motion data is not present in the Android event stream, the next investigation is the controller's Bluetooth HID report descriptor and vendor-specific reports; this may require a separate controlled capture/protocol-analysis step. No claim of IMU support is made until actual motion packets are observed and decoded.

The diagnostic is read-only: it does not pair/unpair devices, alter system Bluetooth settings, enable cameras, or transmit controller data to a server.
