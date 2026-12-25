#!/usr/bin/env bash
# Usage: verify-android-package.sh APK EXPECTED_CERT_SHA256 MIN_EXCLUSIVE_VERSION
# --inspect may be used for the already-published baseline, never for the candidate.
# Expected SHA is the certificate fingerprint, not the APK file digest.
set -euo pipefail
apk="${1:?APK required}"
expected="${2:?Certificate SHA-256 required}"
minimum="${3:?Previous versionCode required}"
expected="${expected,,}"
[[ "$expected" == --inspect || "$expected" =~ ^[0-9a-f]{64}$ ]] || { echo "Expected certificate fingerprint must be 64 hexadecimal characters" >&2; exit 1; }
[[ "$minimum" =~ ^[0-9]+$ ]] || exit 1
tools="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name apksigner | sort -V | tail -1)"
test -x "$tools"
dir="$(dirname "$tools")"
result="$("$tools" verify --print-certs "$apk")"
# Old apksigner prints "Signer #1"; recent build-tools print e.g. "V2 Signer:".
# apksigner must verify the APK first. Across schemes, exactly one distinct
# certificate is required; a different certificate cannot be silently ignored.
mapfile -t parsed < <(sed -nE 's/^(Signer #[0-9]+|V[0-9]+(\.[0-9]+)? Signer( #[0-9]+)?):? certificate SHA-256 digest: ([[:xdigit:]]{64})$/\4/p' <<< "$result" | tr A-F a-f)
digest_lines="$(grep -c 'certificate SHA-256 digest:' <<< "$result" || true)"
[[ "$digest_lines" == "${#parsed[@]}" ]] || { echo "Unrecognized APK signer output" >&2; exit 1; }
mapfile -t signers < <(printf '%s\n' "${parsed[@]}" | sort -u)
[[ "${#signers[@]}" -eq 1 && "${signers[0]}" =~ ^[0-9a-f]{64}$ ]] || { echo "Exactly one distinct APK signer certificate required" >&2; exit 1; }
actual="${signers[0]}"
[[ "$expected" == --inspect || "$actual" == "$expected" ]] || { echo "APK signer does not match expected certificate" >&2; exit 1; }
badging="$("$dir/aapt" dump badging "$apk")"
id="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<< "$badging")"
code="$(sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p" <<< "$badging")"
[[ "$id" == "com.patchself.codexmacro" ]] || { echo "Unexpected APK applicationId" >&2; exit 1; }
[[ "$code" =~ ^[0-9]+$ ]] && (( code > minimum )) || { echo "APK versionCode must be greater than $minimum" >&2; exit 1; }
printf 'applicationId=%s\nversionCode=%s\nsignerSHA256=%s\n' "$id" "$code" "$actual"
