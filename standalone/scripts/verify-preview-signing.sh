#!/usr/bin/env bash
set -euo pipefail

apk=${1:?Provide the signed ARM64 preview APK}
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
apksigner=${APKSIGNER:-"${sdk:?Set ANDROID_HOME or APKSIGNER}/build-tools/36.0.0/apksigner"}
expected=3ceaf4d0d00cce5a4ed7d0ed8bf81d50b68b419e0b2e63bd192c6a26b69cd47f
certificate=$("$apksigner" verify --print-certs "$apk" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
if [[ "$certificate" != "$expected" ]]; then
    printf '%s\n' 'The APK does not use the existing OpenCode Local preview certificate.' >&2
    exit 1
fi
