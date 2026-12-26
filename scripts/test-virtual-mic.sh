#!/usr/bin/env bash
set -Eeuo pipefail

# This script changes emulator/audio settings, so refuse local or self-hosted runners.
if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_ENVIRONMENT:-}" != github-hosted ]]; then
    echo "BLOCKED: use the GitHub-hosted disposable Virtual microphone E2E runner" >&2
    exit 2
fi
# Pin the evidence to the exact checked-out commit (the merge SHA on pull requests).
source_sha=$(git rev-parse HEAD)
if [[ "$source_sha" != "${GITHUB_SHA:-}" ]]; then
    echo "BLOCKED: checked-out source does not match GITHUB_SHA" >&2
    exit 2
fi
# Never use a connected physical device.
export ANDROID_SERIAL=emulator-5558
out=build/virtual
mkdir -p "$out"
trap 'echo "::error::Virtual device check failed at line $LINENO"' ERR
image="system-images;android-35;google_apis;x86_64"
test -c /dev/kvm
sudo chmod a+rw /dev/kvm
# Use a dedicated silent source, with no access to a host microphone.
if ! command -v pulseaudio >/dev/null; then
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends pulseaudio pulseaudio-utils
fi
pulseaudio --start --exit-idle-time=-1
pactl load-module module-null-sink sink_name=virtual_mic rate=48000 channels=1
export PULSE_SOURCE=virtual_mic.monitor
pactl set-default-source "$PULSE_SOURCE"
pactl set-source-mute "$PULSE_SOURCE" 1
sdkmanager --install emulator "$image"
echo no | avdmanager create avd --name virtual-mic --device pixel_6 --package "$image" --force
"$ANDROID_HOME/emulator/emulator" -avd virtual-mic -port 5558 -no-window -no-boot-anim \
    -gpu swiftshader_indirect -no-snapshot -wipe-data > "$out/emulator.log" 2>&1 &
cleanup() {
    adb logcat -d -s PhoneMic AndroidRuntime TestRunner AudioRecord AudioFlinger > "$out/logcat.txt" || true
    if [[ ! -s "$out/mic.trace" ]]; then
        tail -5 "$out/emulator.log" | sed 's/^/::notice title=Emulator::/'
        grep -E 'AudioRecord|AudioFlinger' "$out/logcat.txt" | tail -6 | sed 's/^/::notice title=Audio::/' || true
        tail -2 "$out/logcat.txt" | sed 's/^/::notice title=Android::/'
    fi
    adb emu kill || true
}
trap cleanup EXIT
timeout 300 adb wait-for-device
timeout 300 bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 2; done'
adb shell input keyevent 82
# Keep this disposable emulator awake and unlocked throughout real window-key injection.
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$scale" 0
done
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
pkg=com.patchself.codexmacro
timeout 120 adb shell am instrument -w -e class "$pkg.audio.asr.StreamingAdmissionRuntimeTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/admission.txt"
grep -Fxq 'OK (1 test)' "$out/admission.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/admission.txt"; then exit 1; fi
bash scripts/test-xasr-smoke.sh
