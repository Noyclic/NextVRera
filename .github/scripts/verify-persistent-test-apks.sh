#!/usr/bin/env bash
set -euo pipefail

if [[ "$#" -ne 4 || ! "$2" =~ ^[0-9a-f]{64}$ ]]; then
  echo "Usage: verify-persistent-test-apks.sh APKSIGNER EXPECTED_SHA256 APP_APK PROBE_APK" >&2
  exit 2
fi
signer="$1"
expected="$2"
shift 2

for apk in "$@"; do
  test -s "$apk" || { echo "Missing staged APK: $apk" >&2; exit 1; }
  verification="$("$signer" verify --print-certs "$apk")"
  cert="$(awk '/Signer #[0-9]+ certificate SHA-256 digest:/ {print $NF}' <<< "$verification")"
  if [[ "$cert" != "$expected" ]]; then
    echo "Expected persistent signing certificate not found on $apk." >&2
    exit 1
  fi
  printf '%s certificate_sha256=%s\n' "$(basename "$apk")" "$cert"
done
