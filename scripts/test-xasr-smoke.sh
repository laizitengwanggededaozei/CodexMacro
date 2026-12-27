#!/usr/bin/env bash
set -Eeuo pipefail

# Reuse only the disposable emulator created by test-virtual-mic.sh.
if [[ "$GITHUB_ACTIONS" != true || "$RUNNER_ENVIRONMENT" != github-hosted || "$ANDROID_SERIAL" != emulator-5558 || "$(git rev-parse HEAD)" != "$GITHUB_SHA" ]]; then
    echo 'BLOCKED: X-ASR smoke requires the exact GitHub-hosted emulator' >&2
    exit 2
fi
pkg=com.patchself.codexmacro
out=build/virtual
model=sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05
sha=fa5f63d618e5a01526e275a358bb7772e403f84808a4769fba52cffd8160bf74
archive="$HOME/.cache/codexmacro-xasr-smoke/model.tar.bz2"
work=$(mktemp -d)
device_root="no_backup/xasr-models/$model"
cleanup_smoke() {
    rm -rf "$work"
    rm -f "$archive.part"
    adb shell run-as "$pkg" rm -rf "$device_root" no_backup/xasr-smoke.wav no_backup/xasr-ab-second.wav no_backup/xasr-ab-160 || true
}
trap cleanup_smoke EXIT
mkdir -p "$(dirname "$archive")"
if [[ ! -f "$archive" ]]; then
    curl --fail --location --retry 1 --retry-max-time 180 --connect-timeout 20 --max-time 180 --max-filesize 152043520 \
        --output "$archive.part" "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$model.tar.bz2"
    printf '%s  %s\n' "$sha" "$archive.part" | sha256sum -c -
    mv "$archive.part" "$archive"
fi
test "$(stat -c%s "$archive")" -le 152043520
printf '%s  %s\n' "$sha" "$archive" | sha256sum -c -
# Archive bytes are pinned; extract only five named regular files, never arbitrary archive paths.
python3 - "$archive" "$work" "$model" <<'PY'
import pathlib, shutil, sys, tarfile
archive, work, model = sys.argv[1:]
wanted = {f'{model}/{name}': name for name in ('encoder.int8.onnx', 'decoder.onnx', 'joiner.int8.onnx', 'tokens.txt')}
wanted[f'{model}/test_wavs/0.wav'] = 'xasr-smoke.wav'
wanted[f'{model}/test_wavs/1.wav'] = 'xasr-ab-second.wav'
seen = set()
total = 0
with tarfile.open(archive, 'r:bz2') as tar:
    for item in tar:
        name = item.name.removeprefix('./')
        if name not in wanted:
            continue
        assert item.isfile() and name not in seen and item.size > 0
        total += item.size
        assert total <= 210 * 1024 * 1024
        if wanted[name].endswith('.wav'):
            assert item.size <= 4_000_000
        with tar.extractfile(item) as src, (pathlib.Path(work) / wanted[name]).open('wb') as dst:
            shutil.copyfileobj(src, dst)
        seen.add(name)
assert seen == set(wanted)
PY
printf '%s' "$sha" > "$work/.verified"
adb shell run-as "$pkg" mkdir -p "$device_root"
for f in encoder.int8.onnx decoder.onnx joiner.int8.onnx tokens.txt .verified; do
    timeout 90 adb shell -T "run-as $pkg sh -c 'cat > $device_root/$f'" < "$work/$f"
done
timeout 30 adb shell -T "run-as $pkg sh -c 'cat > no_backup/xasr-smoke.wav'" < "$work/xasr-smoke.wav"
# APK-side XasrModelStore verifies each model file; additionally check the fixture transfer.
wav_sha=$(sha256sum "$work/xasr-smoke.wav" | cut -d' ' -f1)
device_wav_sha=$(adb shell run-as "$pkg" sha256sum no_backup/xasr-smoke.wav | tr -d '\r' | cut -d' ' -f1)
test "$wav_sha" = "$device_wav_sha"
printf 'source=%s\nmodel_archive_sha256=%s\nfixture_wav_sha256=%s\n' "$GITHUB_SHA" "$sha" "$wav_sha" > "$out/xasr-smoke-receipt.txt"
timeout 180 adb shell am instrument -w -e xasrSmoke true -e class "$pkg.audio.asr.XasrSmokeTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/xasr-smoke-test.txt"
grep -Fxq 'OK (1 test)' "$out/xasr-smoke-test.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/xasr-smoke-test.txt"; then exit 1; fi
# Only this tag emits timing metadata. No transcript, private draft or user audio.
adb logcat -d -s XasrSmoke:I '*:S' | grep 'fixture_verified_ms=' | tee "$out/xasr-smoke-timing.txt"
echo '- X-ASR real Android JNI: verified public WAV, streaming partials and bilingual final (offline decoding only; not physical microphone/host latency).' >> "$GITHUB_STEP_SUMMARY"
cat "$out/xasr-smoke-timing.txt" >> "$GITHUB_STEP_SUMMARY"

timeout 180 adb shell am instrument -w -e xasrSmoke true -e class "$pkg.audio.asr.HoldRuntimeTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/hold-runtime-test.txt"
grep -Fxq 'OK (1 test)' "$out/hold-runtime-test.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/hold-runtime-test.txt"; then exit 1; fi
adb logcat -d -s HoldRuntime:I '*:S' | grep 'gesture=hold' | tee "$out/hold-runtime-timing.txt"

timeout 240 adb shell am instrument -w -e xasrSmoke true -e class "$pkg.audio.asr.StablePrefixRuntimeTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/stable-prefix.txt"
adb logcat -d -s StablePrefixRuntime:I '*:S' | tee "$out/stable-prefix-timing.txt"
grep -Fxq 'OK (1 test)' "$out/stable-prefix.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/stable-prefix.txt"; then exit 1; fi
grep -F 'before_release_chars=' "$out/stable-prefix-timing.txt"

# Isolated A/B after all original production regression gates pass. Official 160ms archive
# digest independently published in Open-Skydive packaging docs; verify the upstream bytes.
model160=sherpa-onnx-x-asr-160ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05
sha160=8a6fca056e1a342546edd78be4d50274e2c01898e7b8ae8fc336f6410319c399
archive160="$work/160.tar.bz2"
curl --fail --location --retry 1 --retry-max-time 180 --connect-timeout 20 --max-time 180 --max-filesize 152043520 \
    --output "$archive160" "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$model160.tar.bz2"
test "$(stat -c%s "$archive160")" -le 152043520
printf '%s  %s\n' "$sha160" "$archive160" | sha256sum -c -
mkdir "$work/160"
python3 - "$archive160" "$work/160" "$model160" <<'PY'
import pathlib, shutil, sys, tarfile
archive, work, model = sys.argv[1:]
wanted = {f'{model}/{name}': name for name in ('encoder.int8.onnx','decoder.onnx','joiner.int8.onnx','tokens.txt')}
seen = set()
total = 0
with tarfile.open(archive, 'r:bz2') as tar:
    for item in tar:
        name = item.name.removeprefix('./')
        if name not in wanted:
            continue
        assert item.isfile() and name not in seen and item.size > 0
        total += item.size
        assert total <= 210 * 1024 * 1024
        with tar.extractfile(item) as src, (pathlib.Path(work) / wanted[name]).open('wb') as dst:
            shutil.copyfileobj(src, dst)
        seen.add(name)
assert seen == set(wanted)
PY
adb shell run-as "$pkg" mkdir -p no_backup/xasr-ab-160
for f in encoder.int8.onnx decoder.onnx joiner.int8.onnx tokens.txt; do
    timeout 90 adb shell -T "run-as $pkg sh -c 'cat > no_backup/xasr-ab-160/$f'" < "$work/160/$f"
    file_sha=$(sha256sum "$work/160/$f" | cut -d' ' -f1)
    device_sha=$(adb shell run-as "$pkg" sha256sum "no_backup/xasr-ab-160/$f" | tr -d '\r' | cut -d' ' -f1)
    test "$file_sha" = "$device_sha"
    printf 'chunk=160 file=%s sha=%s\n' "$f" "$file_sha" >> "$out/xasr-ab-receipt.txt"
done
timeout 30 adb shell -T "run-as $pkg sh -c 'cat > no_backup/xasr-ab-second.wav'" < "$work/xasr-ab-second.wav"
second_sha=$(sha256sum "$work/xasr-ab-second.wav" | cut -d' ' -f1)
device_second_sha=$(adb shell run-as "$pkg" sha256sum no_backup/xasr-ab-second.wav | tr -d '\r' | cut -d' ' -f1)
test "$second_sha" = "$device_second_sha"
printf 'archive160_sha256=%s\narchive480_sha256=%s\nfixture0_sha256=%s\nfixture1_sha256=%s\n' "$sha160" "$sha" "$wav_sha" "$second_sha" >> "$out/xasr-ab-receipt.txt"
timeout 240 adb shell am instrument -w -e xasrAB true -e class "$pkg.audio.asr.XasrChunkABTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out/xasr-ab-test.txt"
grep -Fxq 'OK (1 test)' "$out/xasr-ab-test.txt"
if grep -Eq 'INSTRUMENTATION_FAILED|FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -|^I+$' "$out/xasr-ab-test.txt"; then exit 1; fi
adb logcat -d -s XasrAB:I '*:S' | tee "$out/xasr-ab-timing.txt"
test "$(grep -c 'first_audio_ms=' "$out/xasr-ab-timing.txt")" -eq 4
