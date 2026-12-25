#!/usr/bin/env bash
# Pure release policy; does not create, publish or modify releases.
set -euo pipefail
mode="${1:?policy mode required}"
shift
case "$mode" in
  android-transition)
    previous="${1:?previous tag}"; old="${2:?previous signer}"; expected="${3:?new signer}"; allow="${4:?legacy approval}"
    old="${old,,}"; expected="${expected,,}"
    [[ "$old" =~ ^[0-9a-f]{64}$ && "$expected" =~ ^[0-9a-f]{64}$ ]]
    if [[ "$old" == "$expected" ]]; then
      [[ "$allow" == false ]] || { echo "Unnecessary legacy migration override" >&2; exit 1; }
      exit 0
    fi
    # Exact published legacy identities; no override for later signer changes.
    case "$previous:$old" in
      v0.3.0-beta.1:72aaa1a35773f767778c991b2dd50dedde689e9085bd1d1d338cc0ae8736f12f|v0.3.0-beta.2:847a19a19ad3503d1e6ae7b4af927e7318b7f4495da8f84aa88ab06dbdf6ef66) ;;
      *) echo "Signer changed outside the exact approved legacy identities" >&2; exit 1 ;;
    esac
    [[ "$allow" == true ]] || { echo "Signer changed; recover previous key or explicitly approve one-time migration" >&2; exit 1; }
    printf '%s\n' "Android signing identity changes from legacy $previous. Existing legacy beta installs cannot update in place; reinstall is required and app data may be lost. Back up settings first; do not uninstall automatically."
    ;;
  windows-receipt)
    exe="${1:?EXE required}"; receipt="${2:?signature receipt required}"; expected="${3-}"; allow="${4:?unsigned approval}"
    actual="$(sha256sum "$exe" | cut -d' ' -f1)"
    jq -e --arg sha "$actual" '(.sha256 | ascii_downcase) == $sha' "$receipt" >/dev/null
    status="$(jq -r '.status' "$receipt")"
    case "$status" in
      NotSigned)
        [[ "$allow" == true ]] || { echo "Unsigned Windows artifact requires explicit beta-only approval" >&2; exit 1; }
        echo "Windows EXE is unsigned. Windows may show SmartScreen/publisher warnings; a SHA-256 match proves integrity, not publisher identity. Do not disable protections. This is a beta, not a trusted signed Windows release."
        ;;
      Valid)
        [[ "$expected" =~ ^[0-9A-Fa-f]{40}$ ]]
        jq -e --arg cert "$expected" '(.signerThumbprint | ascii_upcase) == ($cert | ascii_upcase)' "$receipt" >/dev/null
        echo "Windows Authenticode signature verified against the configured publisher certificate in the exact build receipt. SmartScreen reputation is separate."
        ;;
      *) echo "Windows signature status $status is invalid" >&2; exit 1 ;;
    esac
    ;;
  *) exit 1 ;;
esac
