#!/usr/bin/env bash
set -Eeuo pipefail

mkdir -p ci-results/screenshots ci-results/diagnostics ci-results/device-artifacts

adb wait-for-device
api_level="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [[ ! "$api_level" =~ ^[0-9]+$ ]]; then
  echo "Invalid emulator SDK value: '$api_level'"
  adb devices -l
  exit 1
fi
if (( api_level < 35 )); then
  echo "Expected Android 15 (SDK 35+) but emulator reported SDK $api_level."
  adb devices -l
  adb shell getprop ro.build.version.sdk || true
  exit 1
fi

boot_completed="$(adb shell getprop sys.boot_completed | tr -d '\r')"
if [[ "$boot_completed" != "1" ]]; then
  echo "Emulator boot is incomplete (sys.boot_completed='$boot_completed')."
  adb shell getprop dev.bootcomplete || true
  adb devices -l
  exit 1
fi

echo "Emulator ready: Android SDK $api_level"
adb shell settings put global window_animation_scale 0 || true
adb shell settings put global transition_animation_scale 0 || true
adb shell settings put global animator_duration_scale 0 || true

test_exit=0
app_test_exit=0
gradle --no-daemon :app:connectedDebugAndroidTest || app_test_exit=$?
test_exit="$app_test_exit"

# connectedDebugAndroidTest may uninstall the target APK after its test run.
# Reinstall QuestPhoneXR, then run the official Khronos loader from an
# independent package with its own native loader binary.
client_test_exit=0
if [[ -s app/build/outputs/apk/debug/app-debug.apk ]]; then
  if ! adb install -r app/build/outputs/apk/debug/app-debug.apk; then
    echo "Could not reinstall QuestPhoneXR before the external client probe."
    client_test_exit=1
  else
    # The adb shell UID is not signed with QuestPhoneXR's certificate.
    # It must not be able to read the exported snapshot provider.
    mkdir -p ci-results/diagnostics
    unauthorized_output="$(adb shell content query --uri content://com.noyclic.questphonexr.endxrinput/controller_state 2>&1 || true)"
    printf '%s\n' "$unauthorized_output" > ci-results/diagnostics/ipc-unauthorized-shell.txt
    if grep -Eq 'Permission Denial|SecurityException|READ_INPUT_SNAPSHOT' <<< "$unauthorized_output"; then
      echo "PASS: untrusted adb shell is denied access to EndXR input IPC." | tee ci-results/diagnostics/ipc-access-control.txt
    else
      echo "FAIL: untrusted adb shell was not denied by the EndXR input provider."
      cat ci-results/diagnostics/ipc-unauthorized-shell.txt
      client_test_exit=1
    fi

    telemetry_query_output="$(adb shell content query --uri content://com.noyclic.questphonexr.endxrtelemetry/runtime_event 2>&1 || true)"
    printf '%s\n' "$telemetry_query_output" > ci-results/diagnostics/telemetry-unauthorized-query.txt
    if grep -Eq 'Permission Denial|SecurityException|READ_INPUT_SNAPSHOT|NextVRera' <<< "$telemetry_query_output"; then
      echo "PASS: untrusted adb shell cannot read EndXR runtime telemetry." | tee -a ci-results/diagnostics/ipc-access-control.txt
    else
      echo "FAIL: untrusted adb shell was not denied runtime telemetry read access."
      cat ci-results/diagnostics/telemetry-unauthorized-query.txt
      client_test_exit=1
    fi

    telemetry_insert_output="$(adb shell content insert --uri content://com.noyclic.questphonexr.endxrtelemetry/runtime_event --bind event:s:xr_create_instance --bind instance_id:s:shell-probe --bind frame_count:l:0 2>&1 || true)"
    printf '%s\n' "$telemetry_insert_output" > ci-results/diagnostics/telemetry-unauthorized-insert.txt
    if grep -Eq 'Permission Denial|SecurityException|WRITE_RUNTIME_EVENT|explicit EndXR telemetry write grant' <<< "$telemetry_insert_output"; then
      echo "PASS: untrusted adb shell cannot write EndXR runtime telemetry." | tee -a ci-results/diagnostics/ipc-access-control.txt
    else
      echo "FAIL: untrusted adb shell was not denied runtime telemetry write access."
      cat ci-results/diagnostics/telemetry-unauthorized-insert.txt
      client_test_exit=1
    fi

    if [[ "$client_test_exit" -eq 0 ]]; then
      gradle --no-daemon :runtime-client-probe:connectedDebugAndroidTest || client_test_exit=$?
    fi
  fi
else
  echo "QuestPhoneXR debug APK is missing; external client discovery cannot run."
  client_test_exit=1
fi
if [[ "$test_exit" -eq 0 && "$client_test_exit" -ne 0 ]]; then
  test_exit="$client_test_exit"
fi

# Keep logcat before the emulator action shuts the device down.
adb logcat -b all -d -v threadtime > ci-results/emulator-logcat.txt || true
grep -Ei 'endxr|openxr|vulkan|OpenGLRenderer|FATAL EXCEPTION|Fatal signal|DEBUG   :' ci-results/emulator-logcat.txt > ci-results/endxr-native-filtered.log || true

# Instrumentation exports files through MediaStore to shared Downloads before
# Gradle removes the target and test APKs. This survives package uninstall on API 35.
adb pull /sdcard/Download/QuestPhoneXR-CI/. ci-results/device-artifacts/ || true
if compgen -G "ci-results/device-artifacts/*.png" > /dev/null; then
  cp ci-results/device-artifacts/*.png ci-results/screenshots/
fi
# MediaStore may append the MIME-derived .txt extension to a .log display name.
if [[ -s ci-results/device-artifacts/endxr-openxr-latest.log ]]; then
  cp ci-results/device-artifacts/endxr-openxr-latest.log ci-results/diagnostics/endxr-openxr-latest.log
elif [[ -s ci-results/device-artifacts/endxr-openxr-latest.log.txt ]]; then
  cp ci-results/device-artifacts/endxr-openxr-latest.log.txt ci-results/diagnostics/endxr-openxr-latest.log
fi
for report in runtime-broker-probe.txt external-client-probe.txt openxr-loader-client-probe.txt openxr-foreground-recovery.txt external-openxr-compatibility.json; do
  if [[ -s "ci-results/device-artifacts/$report" ]]; then
    cp "ci-results/device-artifacts/$report" ci-results/diagnostics/
  fi
done
# MediaStore may append a MIME-derived extension on some Android builds.
if [[ ! -s ci-results/diagnostics/external-openxr-compatibility.json && -s ci-results/device-artifacts/external-openxr-compatibility.json.txt ]]; then
  cp ci-results/device-artifacts/external-openxr-compatibility.json.txt ci-results/diagnostics/external-openxr-compatibility.json
fi

# Keep an independent final emulator screenshot even if a UI test failed.
adb exec-out screencap -p > ci-results/screenshots/emulator-final.png || true

if [[ -d app/build/reports/androidTests/connected ]]; then
  cp -R app/build/reports/androidTests/connected ci-results/
fi
if [[ -d app/build/outputs/androidTest-results/connected ]]; then
  cp -R app/build/outputs/androidTest-results/connected ci-results/
fi
if [[ -d runtime-client-probe/build/reports/androidTests/connected ]]; then
  cp -R runtime-client-probe/build/reports/androidTests/connected ci-results/
fi
if [[ -d runtime-client-probe/build/outputs/androidTest-results/connected ]]; then
  cp -R runtime-client-probe/build/outputs/androidTest-results/connected ci-results/
fi

if [[ "$test_exit" -eq 0 ]]; then
  test -s ci-results/diagnostics/endxr-openxr-latest.log || {
    echo "Instrumentation tests passed but the exported OpenXR diagnostic report is missing."
    test_exit=1
  }
  test -s ci-results/diagnostics/runtime-broker-probe.txt || {
    echo "Instrumentation tests passed but the RuntimeBroker discovery report is missing."
    test_exit=1
  }
  test -s ci-results/diagnostics/external-client-probe.txt || {
    echo "Instrumentation tests passed but the separate-package service report is missing."
    test_exit=1
  }
  test -s ci-results/diagnostics/openxr-loader-client-probe.txt || {
    echo "Instrumentation tests passed but the official Khronos loader report is missing."
    test_exit=1
  }
  test -s ci-results/diagnostics/openxr-foreground-recovery.txt || {
    echo "Instrumentation tests passed but the external foreground recovery report is missing."
    test_exit=1
  }
  test -s ci-results/diagnostics/external-openxr-compatibility.json || {
    echo "Instrumentation tests passed but the structured external compatibility report is missing."
    test_exit=1
  }
  test -s ci-results/screenshots/mode-selection.png || {
    echo "Instrumentation tests passed but the mode-selection screenshot is missing."
    test_exit=1
  }
  test -s ci-results/screenshots/game-library.png || {
    echo "Instrumentation tests passed but the game-library screenshot is missing."
    test_exit=1
  }
  test -s ci-results/screenshots/sandbox-diagnostics-button.png || {
    echo "Instrumentation tests passed but the Sandbox diagnostics screenshot is missing."
    test_exit=1
  }
  test -s ci-results/screenshots/runtime-readiness.png || {
    echo "Instrumentation tests passed but the EndXR readiness screenshot is missing."
    test_exit=1
  }
fi

exit "$test_exit"
