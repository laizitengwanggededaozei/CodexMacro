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
emulator_pid=$!
cleanup() {
    timeout 10 adb logcat -d -s PhoneMic AndroidRuntime TestRunner AudioRecord AudioFlinger > "$out/logcat.txt" || true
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
adb_reconnected=false
# The hosted emulator sometimes briefly reports offline between successful
# instrumentation and artifact reads. Wait only for this disposable serial,
# never reboot or re-run assertions merely to turn a failed test green.
wait_online() {
    if [[ "$(timeout 3 adb -s "$ANDROID_SERIAL" get-state 2>/dev/null || true)" == device ]]; then return 0; fi
    local deadline=$((SECONDS + 30)) reconnect_after=$((SECONDS + 10))
    {
        date -u
        ps -p "$emulator_pid" -o pid,stat,comm || true
        timeout 3 adb devices -l || true
    } >> "$out/adb-offline.txt" 2>&1
    while (( SECONDS < deadline )); do
        if [[ "$(timeout 3 adb -s "$ANDROID_SERIAL" get-state 2>/dev/null || true)" == device ]]; then
            echo "::notice::Disposable emulator ADB transport recovered"
            return 0
        fi
        if ! kill -0 "$emulator_pid" 2>/dev/null; then break; fi
        if [[ "$adb_reconnected" == false ]] && (( SECONDS >= reconnect_after )); then
            adb_reconnected=true
            timeout 5 adb -s "$ANDROID_SERIAL" reconnect >> "$out/adb-offline.txt" 2>&1 || true
        fi
        sleep 1
    done
    echo "::error::Disposable emulator ADB transport did not recover"
    exit 1
}
# Preserve actual nonempty artifacts immediately after their suite. Only a
# transient transport outage may delay retrieval; no synthetic screenshots.
collect_evidence() {
    local file=$1
    wait_online || return 1
    if ! timeout 5 adb shell run-as "$pkg" test -s "files/$file" ||
        ! timeout 10 adb exec-out run-as "$pkg" cat "files/$file" > "$out/$file.part"; then
        wait_online || return 1
        timeout 5 adb shell run-as "$pkg" test -s "files/$file" &&
            timeout 10 adb exec-out run-as "$pkg" cat "files/$file" > "$out/$file.part" || return 1
    fi
    test -s "$out/$file.part" || return 1
    if [[ "$file" == *.png ]]; then file "$out/$file.part" | grep -q 'PNG image data' || return 1; fi
    mv "$out/$file.part" "$out/$file"
}
run_suite() {
    local name=$1 count=$2 viewport=${3:-default}
    local report="$out/$name${viewport:+-$viewport}.txt"
    wait_online || return 1
    timeout 180 adb shell am instrument -w -e virtualMic true -e viewport "$viewport" -e class "$pkg.$name" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$report" || return 1
    if ! grep -Fxq "OK ($count)" "$report" || grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$report"; then
        local message
        message=$(grep -vE '^[[:space:]]+at ' "$report" | tail -40 | tr '\n' ' ' | cut -c1-2000)
        echo "::error title=$name::${message//%/%25}"
        adb logcat -d -s PhoneMic | tail -5 | sed 's/^/::error title=PhoneMic::/'
        return 1
    fi
    echo "::notice title=$name::Passed ($count)"
    echo "- $name passed ($count)" >> "$GITHUB_STEP_SUMMARY"
    wait_online
}
failed=0
if run_suite VirtualMicTest '4 tests'; then
    for file in mic.trace mic.png; do
        collect_evidence "$file"
    done
    file "$out/mic.png" | grep -q 'PNG image data'
    {
        printf 'source=%s\n' "$source_sha"
        sha256sum app/build/outputs/apk/debug/app-debug.apk \
            app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
            "$out/mic.trace" "$out/mic.png"
    } > "$out/receipt.txt"
    echo "trace_ready=true" >> "$GITHUB_OUTPUT"
else
    failed=1
fi
run_suite audio.asr.LocalAsrMicTest '4 tests' || failed=1
run_suite audio.asr.StreamingAdmissionRuntimeTest '1 test' || failed=1
run_suite DialControlTest '5 tests' || failed=1
run_suite CodexMacroUiTest '6 tests' || failed=1
# Preserve the actual offline Activity viewport of the original controller board.
for file in controller-portrait.png controller-portrait.txt; do
    if adb shell run-as "$pkg" test -s "files/$file"; then
        collect_evidence "$file"
    fi
done
run_suite PredictionTabTest '4 tests' || failed=1
run_suite ControllerPresentationTest '4 tests' || failed=1
# The same app/test APK is exercised in the real tall, landscape, compact and larger-font viewports.
run_controller_viewport() {
    local viewport=$1
    wait_online
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
    # Only remove the known third-party launcher ANR; the app under test must remain subject to normal ANR failure.
    local current_focus
    current_focus=$(adb shell dumpsys window | grep -F "mCurrentFocus=" || true)
    if [[ "$current_focus" == *"Application Not Responding: com.google.android.apps.nexuslauncher"* ]]; then
        echo "::notice::Removing external launcher ANR overlay from disposable test device"
        adb shell am force-stop com.google.android.apps.nexuslauncher
    fi
    run_suite ControllerGestureTest '2 tests' "$viewport" || {
        failed=1
        adb shell dumpsys window > "$out/window-$viewport.txt" || true
        adb shell dumpsys power > "$out/power-$viewport.txt" || true
    }
    for file in "controller-$viewport.txt" "controller-$viewport-native.png" "controller-$viewport-custom.png" "controller-$viewport-cross.png" "controller-$viewport-transcript.png"; do
        if ! collect_evidence "$file"; then
            echo "::error::Missing or invalid controller evidence: $file"
            failed=1
        fi
    done
    case "$viewport" in
        tall) collect_evidence controller-tall-cross-drag.png || failed=1 ;;
        compact-font)
            for file in controller-compact-font-recovering.png controller-compact-font-error.png controller-compact-font-headset-error.png controller-compact-font-recording.png; do
                if ! collect_evidence "$file"; then
                    echo "::error::Missing or invalid controller status evidence: $file"
                    failed=1
                fi
            done ;;
    esac
    wait_online
}
run_controller_viewport tall
# Display overrides are confined to this disposable emulator, never a user's phone.
adb shell wm density 420
adb shell wm size 840x1260
adb shell settings put system font_scale 1.0
run_controller_viewport compact
adb shell settings put system font_scale 1.5
run_controller_viewport compact-font
adb shell wm size 1600x2100
run_controller_viewport large-font
adb shell settings put system font_scale 1.0
adb shell wm size reset
adb shell wm density reset
# Exercise the original landscape board in a real wide emulator viewport.
adb shell wm user-rotation lock 1
run_suite PredictionTabLandscapeTest '1 test' || failed=1
# Reassert for the fresh Activity; each landscape test also waits for its actual root.
adb shell wm user-rotation lock 1
run_controller_viewport landscape
if adb shell run-as "$pkg" test -s files/controller-landscape-virtual.png; then
    collect_evidence controller-landscape-virtual.png
fi
adb shell wm user-rotation lock 0
adb shell wm user-rotation free
if (( failed != 0 )); then
    echo "::notice::Staging-only ASR diagnostic will run after unrelated viewport failure; original failure remains fatal."
fi
wait_online
bash scripts/test-xasr-smoke.sh || failed=1
exit "$failed"
