#!/usr/bin/env bash
set -euo pipefail

temp="$(mktemp -d)"
trap 'rm -rf -- "$temp"' EXIT
sha="$(printf '%064x' 17)"
other="$(printf '%064x' 23)"
mkdir -p "$temp/gradle" "$temp/delivery"
printf '%s\n' "$sha" > "$temp/delivery/app-debug.apk"
printf '%s\n' "$sha" > "$temp/delivery/runtime-client-probe-debug.apk"
printf '%s\n' "$other" > "$temp/gradle/app-debug.apk"
cat > "$temp/signer" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == verify && "$2" == --print-certs ]]
printf 'Signer #1 certificate SHA-256 digest: %s\n' "$(cat "$3")"
STUB
chmod +x "$temp/signer"

verify() {
  bash .github/scripts/verify-persistent-test-apks.sh "$temp/signer" "$sha" "$@"
}
verify "$temp/delivery/app-debug.apk" "$temp/delivery/runtime-client-probe-debug.apk"
if verify "$temp/gradle/app-debug.apk" "$temp/delivery/runtime-client-probe-debug.apk"; then
  echo "Verification accepted an APK repackaged with the runner's debug key." >&2
  exit 1
fi
if verify "$temp/missing.apk" "$temp/delivery/runtime-client-probe-debug.apk"; then
  echo "Verification accepted a missing artifact." >&2
  exit 1
fi
echo "Artifact certificate regression checks passed."
