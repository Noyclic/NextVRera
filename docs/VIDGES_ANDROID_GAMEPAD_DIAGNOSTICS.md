# VIDGES YZC-05 / Android gamepad diagnostic

Open **Тест джойстика · VIDGES / Bluetooth** from the NextVRera game library while both controllers are paired.

## Test procedure
1. Pair the left and right controllers separately in Android Bluetooth settings.
2. Open the diagnostic screen and confirm that two distinct gamepad/joystick devices are listed.
3. Move one stick at a time through its full range; observe the live axis names and values.
4. Slowly rotate and tilt each controller around all three physical axes. The report explicitly shows Android MotionEvent candidates X/Y/Z and RX/RY/RZ, marking axes not declared by Android as NOT_EXPOSED.
5. Press and release every button and trigger; observe the key events and analog axes.
6. Repeat for the second controller.
7. Copy the report and share it for analysis.

## What this screen can establish
- Whether Android exposes each controller as an InputDevice with gamepad/joystick sources.
- The Android device ID, descriptor, vendor/product IDs, declared motion ranges and public key/axis events.
- Which controls Android actually delivers to a foreground Activity.

## Important limits
This is not a raw Bluetooth/HCI sniffer and does not decode proprietary controller packets. Each VIDGES controller is specified by the user as having a six-axis IMU: three accelerometer axes and three gyroscope axes. The tester now explicitly checks the common Android motion-axis candidates X/Y/Z and RX/RY/RZ. These are only candidate Android axis slots: their presence does not by itself prove which physical sensor they represent, and their absence from InputDevice does **not** prove the controller lacks the IMU. Android's SensorManager generally enumerates sensors exposed by the phone, not arbitrary IMUs embedded in Bluetooth HID gamepads. Steam support on PC is evidence that a PC-side driver/protocol path can use motion controls, not proof that Android exposes the same data.

If the sticks/buttons are missing or mis-mapped, the report gives us the Android-visible names and axes to build a mapping layer. If motion data is not present in the Android event stream, the next investigation is the controller's Bluetooth HID report descriptor and vendor-specific reports; this may require a separate controlled capture/protocol-analysis step. No claim of IMU support is made until actual motion packets are observed and decoded.

The diagnostic is read-only: it does not pair/unpair devices, alter system Bluetooth settings, enable cameras, or transmit controller data to a server.
