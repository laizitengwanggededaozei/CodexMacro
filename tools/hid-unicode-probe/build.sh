#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_HOME}}"
BT=$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
PLATFORM=$(find "$SDK/platforms" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
mkdir -p out/classes out/dex
javac -source 8 -target 8 -classpath "$PLATFORM/android.jar" -d out/classes $(find src/main/java -name '*.java')
"$BT/d8" --min-api 31 --lib "$PLATFORM/android.jar" --output out/dex $(find out/classes -name '*.class')
"$BT/aapt" package -f -M src/main/AndroidManifest.xml -I "$PLATFORM/android.jar" -F out/raw.apk
(cd out/dex && "$BT/aapt" add ../raw.apk classes.dex)
"$BT/zipalign" -p -f 4 out/raw.apk out/aligned.apk
keytool -genkeypair -alias test -keystore out/key.jks -storepass android -keypass android -dname "CN=Isolated HID Probe" -keyalg RSA -keysize 2048 -validity 90 >/dev/null
"$BT/apksigner" sign --ks out/key.jks --ks-pass pass:android --key-pass pass:android --out out/hid-probe.apk out/aligned.apk
"$BT/apksigner" verify --verbose out/hid-probe.apk
