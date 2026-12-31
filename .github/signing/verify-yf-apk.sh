#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 || ! $3 =~ ^[a-f0-9]{64}$ ]]; then
  echo 'Usage: verify-yf-apk.sh BUILD_TOOLS_DIR APK EXPECTED_CERT_SHA256' >&2
  exit 2
fi

sdk=$1
apk=$2
expected=$3
badging=$("$sdk/aapt2" dump badging "$apk")
if [[ $badging != "package: name='com.openminis.app.yf' "* ]]; then
  echo 'Unexpected APK application ID.' >&2
  exit 1
fi

# Validate the Android 8 (minSdk), 9 (v3), and 13+ (v3.1) views as well
# as the default platform range, so a differing rotation signer cannot pass.
check_signer() {
  local report
  report=$("$sdk/apksigner" verify --print-certs "$@" "$apk") || return 1
  local digests=()
  mapfile -t digests < <(printf '%s\n' "$report" | perl -ne 'print "$1\n" if /^Signer #\d+ certificate SHA-256 digest: (\S+)\s*$/')
  if [[ ${#digests[@]} != 1 || ${digests[0]} != "$expected" ]]; then
    echo 'APK does not have exactly the pinned certificate.' >&2
    return 1
  fi
}
check_signer
for api in 26 28 33; do
  check_signer --min-sdk-version "$api" --max-sdk-version "$api"
done
printf 'Verified com.openminis.app.yf signer SHA-256: %s\n' "$expected"
