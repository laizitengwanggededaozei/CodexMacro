#!/usr/bin/env bash
set -euo pipefail

# Run on a disposable Ubuntu runner only. Never use a connected physical device.
export ANDROID_SERIAL=emulator-5558
out=build/virtual
mkdir -p "$out"
image="system-images;android-35;google_apis;x86_64"
test -c /dev/kvm
sudo chmod a+rw /dev/kvm
sdkmanager --install emulator "$image"
echo no | avdmanager create avd --name virtual-mic --device pixel_6 --package "$image" --force
"$ANDROID_HOME/emulator/emulator" -avd virtual-mic -port 5558 -no-window -no-audio -no-boot-anim \
    -gpu swiftshader_indirect -no-snapshot -wipe-data > "$out/emulator.log" 2>&1 &
cleanup() {
    adb logcat -d -s PhoneMic AndroidRuntime TestRunner > "$out/logcat.txt" || true
    adb emu kill || true
}
trap cleanup EXIT
timeout 300 adb wait-for-device
timeout 300 bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 2; done'
adb shell input keyevent 82
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$scale" 0
done
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
pkg=com.patchself.codexmacro
run_suite() {
    local name=$1 count=$2
    adb shell am instrument -w -e virtualMic true -e class "$pkg.$name" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/$name.txt"
    grep -Fxq "OK ($count)" "$out/$name.txt"
    ! grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -' "$out/$name.txt"
}
run_suite VirtualMicTest '1 test'
for file in mic.trace mic.png; do
    adb exec-out run-as "$pkg" cat "files/$file" > "$out/$file"
    test -s "$out/$file"
done
run_suite DialControlTest '3 tests'
run_suite CodexMacroUiTest '5 tests'
