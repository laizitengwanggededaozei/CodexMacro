#!/usr/bin/env bash
# Isolated test keys only; fixtures are never uploaded as release artifacts.
set -euo pipefail
work="$(mktemp -d)"
emulator_started=false
cleanup() {
  if [[ "$emulator_started" == true ]]; then adb -s emulator-5556 emu kill >/dev/null 2>&1 || true; fi
  rm -rf "$work"
}
trap cleanup EXIT
apk=app/build/outputs/apk/debug/app-debug.apk
cp "$apk" "$work/new-debug.apk"
./gradlew -Pandroid.builder.sdkDownload=true -PcodexMacroFixtureVersionCode=5 :app:assembleDebug
cp "$apk" "$work/old-debug.apk"
# Restore the ordinary current debug artifact even though these fixtures are separate.
cp "$work/new-debug.apk" "$apk"
signer="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name apksigner | sort -V | tail -1)"
for key in good wrong; do
  keytool -genkeypair -keystore "$work/$key.p12" -storetype PKCS12 -storepass fixture-only -keypass fixture-only -alias fixture -keyalg RSA -keysize 2048 -validity 30 -dname "CN=CodexMacro disposable CI $key" >/dev/null 2>&1
done
sign() {
  "$signer" sign --ks "$work/$1.p12" --ks-pass pass:fixture-only --key-pass pass:fixture-only --ks-key-alias fixture --out "$work/$3.apk" "$work/$2-debug.apk"
}
sign good old old
sign wrong new wrong
sign good new new
expected="$(keytool -exportcert -alias fixture -keystore "$work/good.p12" -storepass fixture-only | sha256sum | cut -d' ' -f1)"
reject() {
  local reason="$1"; shift
  local result
  if result="$("$@" 2>&1)"; then echo "Unexpected acceptance" >&2; exit 1; fi
  printf '%s\n' "$result"
  grep -Fq "$reason" <<< "$result"
}
reject 'APK signer does not match expected certificate' bash scripts/verify-android-package.sh "$work/wrong.apk" "$expected" 5
reject 'APK versionCode must be greater than 5' bash scripts/verify-android-package.sh "$work/old.apk" "$expected" 5
bash scripts/verify-android-package.sh "$work/new.apk" "$expected" 5
# Verify the actual non-debug release candidate using a disposable key too.
# This artifact is removed by the trap and never used for publishing.
"$signer" sign --ks "$work/good.p12" --ks-pass pass:fixture-only --key-pass pass:fixture-only --ks-key-alias fixture --out "$work/release-fixture.apk" app/build/outputs/apk/release/app-release-unsigned.apk
bash scripts/verify-android-package.sh "$work/release-fixture.apk" "$expected" 5

if [[ "${RUN_EMULATOR:-false}" != true ]]; then
  echo "Static package gates passed; emulator is not required for this change."
  exit 0
fi
# Actual package-manager acceptance, with a disposable debug app/data marker.
test "${GITHUB_ACTIONS:-}" = true || { echo "Emulator check requires isolated CI" >&2; exit 1; }
export ANDROID_SERIAL=emulator-5556
# Do not substitute a real user phone or install a release certificate here.
test -c /dev/kvm || { echo "KVM unavailable; actual Android upgrade check not run" >&2; exit 1; }
sudo chmod a+rw /dev/kvm
image="system-images;android-35;google_apis;x86_64"
sdkmanager --install "emulator" "$image"
echo no | avdmanager create avd --name codexmacro-signing-fixture --package "$image" --force
"$ANDROID_HOME/emulator/emulator" -avd codexmacro-signing-fixture -port 5556 -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -wipe-data > "$work/emulator.log" 2>&1 &
emulator_started=true
timeout 300 adb wait-for-device
timeout 300 bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 2; done'
adb shell input keyevent 82
# This is a complete package-manager fixture, not a test of incremental
# streaming/IncFS. Do not race adb's incremental install lifecycle against
# the app-private marker reads.
adb install --no-incremental "$work/old.apk"
id=com.patchself.codexmacro
adb shell "run-as $id mkdir -p files"
adb shell "run-as $id sh -c 'echo retained-data > files/signing-fixture'"
# Android itself, not only the script, must reject wrong-key replacement.
wrong="$(adb install --no-incremental -r "$work/wrong.apk" 2>&1 || true)"
grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE' <<< "$wrong"
test "$(adb shell "run-as $id cat files/signing-fixture" | tr -d '\r')" = retained-data
adb install --no-incremental -r "$work/new.apk"
test "$(adb shell "run-as $id cat files/signing-fixture" | tr -d '\r')" = retained-data
downgrade="$(adb install --no-incremental -r "$work/old.apk" 2>&1 || true)"
grep -q 'INSTALL_FAILED_VERSION_DOWNGRADE' <<< "$downgrade"
test "$(adb shell "run-as $id cat files/signing-fixture" | tr -d '\r')" = retained-data
echo "Android package-manager rejected different signer and downgrade; accepted same signer v5 -> current preserving app data."
