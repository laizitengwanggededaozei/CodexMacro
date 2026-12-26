#!/usr/bin/env bash
set -Eeuo pipefail
# This is only a diagnostic CI branch on a disposable hosted emulator.
if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_ENVIRONMENT:-}" != github-hosted || "${GITHUB_REF:-}" != refs/heads/diagnostic/release-runtime-39fee1ba-20261226 ]]; then
    echo 'BLOCKED: exact diagnostic branch and hosted emulator required' >&2
    exit 2
fi
test -f "$RELEASE_TEST_APK"
printf '%s  %s\n' "$RELEASE_TEST_SHA" "$RELEASE_TEST_APK" | sha256sum -c -

# Reuse the production E2E emulator setup without installing the debug app.
prefix="$RUNNER_TEMP/release-runtime-bootstrap.sh"
python3 - "$prefix" <<'PY'
import pathlib,sys
s=pathlib.Path('scripts/test-virtual-mic.sh').read_text()
anchor='pkg=com.patchself.codexmacro\n'
assert s.count(anchor)==1
s=s.split(anchor)[0]+anchor
old='adb install -g app/build/outputs/apk/debug/app-debug.apk'
assert s.count(old)==1
pathlib.Path(sys.argv[1]).write_text(s.replace(old,'adb install -g "$RELEASE_TEST_APK"'))
PY
# Existing setup guards, silent PCM host, test APK installation and cleanup remain.
source "$prefix"
# A production release is not debuggable. Never change its manifest or attempt
# run-as on a user's device. Use only a root-capable disposable Google APIs emulator.
adb root || true
timeout 60 adb wait-for-device
root_id="$(adb shell id | tr -d '\r')"
if [[ "$root_id" != uid=0* ]]; then
    echo 'BLOCKED: non-debuggable release fixture provisioning needs a userdebug emulator (adb root unavailable)' | tee "$out/release-runtime-blocker.txt"
    exit 2
fi
installed="$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package://p')"
test -n "$installed"
test "$(printf '%s\n' "$installed" | wc -l)" -eq 1
installed_sha="$(adb shell sha256sum "$installed" | tr -d '\r' | cut -d' ' -f1)"
test "$installed_sha" = "$RELEASE_TEST_SHA"
printf 'installed_release_sha256=%s\n' "$installed_sha" >> "$out/release-runtime-receipt.txt"
adb shell dumpsys package "$pkg" | grep -E 'versionCode=|versionName=|debuggable' > "$out/release-installed-identity.txt"
adb shell pm list instrumentation | grep -F "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/instrumentation-identity.txt"

# Existing UI suite drives real production MainActivity, which is declared in
# both manifests. Debug-only ComponentActivity test manifest is not shipped.
timeout 180 adb shell am instrument -w -e virtualMic true -e viewport default -e class "$pkg.CodexMacroUiTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/release-main-ui.txt"
grep -Fxq 'OK (6 tests)' "$out/release-main-ui.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/release-main-ui.txt"; then exit 1; fi

# Reuse the exact published-model smoke script, adapting only fixture I/O for
# the non-debuggable release sandbox on this disposable root-capable emulator.
# Its pinned archive hashes, fixture selection, JNI test and assertions remain unchanged.
smoke="$RUNNER_TEMP/release-runtime-smoke.sh"
python3 - "$smoke" <<'PY'
import pathlib,sys
s=pathlib.Path('scripts/test-xasr-smoke.sh').read_text()
def replace(old,new):
    global s
    assert s.count(old)==1, old
    s=s.replace(old,new)
replace('device_root="no_backup/xasr-models/$model"', '''device_root="/data/user/0/$pkg/no_backup/xasr-models/$model"
device_wav="/data/user/0/$pkg/no_backup/xasr-smoke.wav"
app_uid=$(adb shell stat -c %u "/data/user/0/$pkg" | tr -d '\\r')
[[ "$app_uid" =~ ^[0-9]+$ ]] && (( app_uid >= 10000 ))''')
replace('adb shell run-as "$pkg" rm -rf "$device_root" no_backup/xasr-smoke.wav || true','adb shell rm -rf "$device_root" "$device_wav" || true')
replace('adb shell run-as "$pkg" mkdir -p "$device_root"','adb shell mkdir -p "$device_root"')
replace('timeout 90 adb shell -T "run-as $pkg sh -c \'cat > $device_root/$f\'" < "$work/$f"','timeout 90 adb shell -T "cat > $device_root/$f" < "$work/$f"')
replace('timeout 30 adb shell -T "run-as $pkg sh -c \'cat > no_backup/xasr-smoke.wav\'" < "$work/xasr-smoke.wav"','''timeout 30 adb shell -T "cat > $device_wav" < "$work/xasr-smoke.wav"
adb shell chown -R "$app_uid:$app_uid" "/data/user/0/$pkg/no_backup/xasr-models" "$device_wav"
adb shell restorecon -RF "/data/user/0/$pkg/no_backup/xasr-models" "$device_wav"
test "$(adb shell stat -c %u "$device_wav" | tr -d '\\r')" = "$app_uid"''')
replace('adb shell run-as "$pkg" sha256sum no_backup/xasr-smoke.wav','adb shell sha256sum "$device_wav"')
# While verified public files remain present, perform actual release PhoneMic
# and gesture state-machine capture with the same X-ASR engine and a simulated
# local final-report sink, deliberately with no receiver, epoch, or BLE host.
s += '''
timeout 180 adb shell am instrument -w -e releaseRuntime true -e class "$pkg.audio.asr.ReleaseRuntimeDiagnosticTest" \\
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\\r' | tee "$out/release-runtime-test.txt"
grep -Fxq 'OK (2 tests)' "$out/release-runtime-test.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/release-runtime-test.txt"; then exit 1; fi
adb logcat -d -s ReleaseRuntime:I '*:S' | grep 'release_non_debuggable=true' | tee "$out/release-runtime-timing.txt"
'''
pathlib.Path(sys.argv[1]).write_text(s)
PY
bash -n "$smoke"
bash "$smoke"
printf '\nExact non-debuggable release payload: MainActivity UI / JNI public WAV / capture gesture / no-receiver final HID encoding passed. No physical BLE or Windows input proof.\n' >> "$GITHUB_STEP_SUMMARY"
