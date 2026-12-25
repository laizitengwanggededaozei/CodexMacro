#!/usr/bin/env bash
# Usage: verify-android-package.sh APK EXPECTED_CERT_SHA256 MIN_EXCLUSIVE_VERSION
# Expected SHA is the certificate fingerprint, not the APK file digest.
set -euo pipefail
apk="${1:?APK required}"
expected="${2:?Certificate SHA-256 required}"
minimum="${3:?Previous versionCode required}"
expected="${expected,,}"
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] || { echo "Expected certificate fingerprint must be 64 hexadecimal characters" >&2; exit 1; }
[[ "$minimum" =~ ^[0-9]+$ ]] || exit 1
tools="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name apksigner | sort -V | tail -1)"
test -x "$tools"
dir="$(dirname "$tools")"
result="$("$tools" verify --print-certs "$apk")"
# Reject multi-signer artifacts: the published identity is one pinned certificate.
mapfile -t signers < <(sed -n 's/^Signer #[0-9]\+ certificate SHA-256 digest: //p' <<< "$result")
[[ "${#signers[@]}" -eq 1 ]] || { echo "Exactly one APK signer required" >&2; exit 1; }
actual="${signers[0],,}"
[[ "$actual" == "$expected" ]] || { echo "APK signer does not match expected certificate" >&2; exit 1; }
badging="$("$dir/aapt" dump badging "$apk")"
id="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<< "$badging")"
code="$(sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p" <<< "$badging")"
[[ "$id" == "com.patchself.codexmacro" ]] || { echo "Unexpected APK applicationId" >&2; exit 1; }
[[ "$code" =~ ^[0-9]+$ ]] && (( code > minimum )) || { echo "APK versionCode must be greater than $minimum" >&2; exit 1; }
printf 'applicationId=%s\nversionCode=%s\nsignerSHA256=%s\n' "$id" "$code" "$actual"
