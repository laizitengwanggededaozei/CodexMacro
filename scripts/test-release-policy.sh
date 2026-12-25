#!/usr/bin/env bash
set -euo pipefail
policy=scripts/verify-release-policy.sh
legacy1=72aaa1a35773f767778c991b2dd50dedde689e9085bd1d1d338cc0ae8736f12f
legacy2=847a19a19ad3503d1e6ae7b4af927e7318b7f4495da8f84aa88ab06dbdf6ef66
fixture="$(printf 'disposable identity for policy fixtures' | sha256sum | cut -d' ' -f1)"
reject() { if "$@"; then echo "Unexpected acceptance" >&2; exit 1; fi; }
reject bash "$policy" android-transition v0.3.0-beta.2 "$legacy2" "$fixture" false
reject bash "$policy" android-transition v0.3.0-beta.2 "$legacy1" "$fixture" true
reject bash "$policy" android-transition v0.3.0-beta.3 "$legacy2" "$fixture" true
reject bash "$policy" android-transition v0.3.0-beta.3 "$fixture" "$fixture" true
bash "$policy" android-transition v0.3.0-beta.1 "$legacy1" "$fixture" true | grep -q 'reinstall is required'
bash "$policy" android-transition v0.3.0-beta.2 "$legacy2" "$fixture" true | grep -q 'reinstall is required'
bash "$policy" android-transition v0.3.0-beta.3 "$fixture" "$fixture" false
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
echo test-only > "$work/exe"
digest="$(sha256sum "$work/exe" | cut -d' ' -f1)"
pin=1234567890123456789012345678901234567890
receipt() { jq -n --arg sha "$1" --arg status "$2" --arg cert "$3" '{sha256:$sha,status:$status,signerThumbprint:$cert}' > "$work/receipt.json"; }
receipt "$fixture" NotSigned ""
reject bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "" true
receipt "$digest" HashMismatch "$pin"
reject bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "$pin" true
receipt "$digest" Valid "$pin"
reject bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "" true
reject bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" 0000000000000000000000000000000000000000 true
bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "$pin" false | grep -q 'configured publisher'
receipt "$digest" NotSigned ""
reject bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "" false
bash "$policy" windows-receipt "$work/exe" "$work/receipt.json" "" true | grep -q 'unsigned'
echo "Release policy accepted only exact legacy migrations, pinned Windows signatures or explicit unsigned betas."
