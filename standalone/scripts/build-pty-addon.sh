#!/usr/bin/env bash
# Build the N-API PTY addon (ocpty-addon.c -> libocpty.so) for the Node 24 runtime.
# Usage: build-pty-addon.sh <armeabi-v7a|x86_64|arm64-v8a|host> <output.so> [node-include-dir]
# Android targets need ANDROID_NDK_HOME (or ANDROID_HOME with an ndk/ directory).
# host builds against the headers of the Node running the CI smoke tests.
set -euo pipefail
APP=$(cd -- "$(dirname -- "$0")/../.." && pwd)
ABI="${1:?abi required}"
OUT="${2:?output path required}"
INCLUDE="${3:-}"
SOURCE="$APP/standalone/native/ocpty-addon.c"
mkdir -p "$(dirname -- "$OUT")"

case "$ABI" in
  host)
    CC="${CC:-cc}"
    if [[ -z "$INCLUDE" ]]; then
      NODE_BIN="${OC_NODE:-$(command -v node || true)}"
      [[ -n "$NODE_BIN" ]] || { echo "node not found; pass the include dir" >&2; exit 2; }
      INCLUDE="$("$NODE_BIN" -p 'require("path").resolve(process.execPath, "../../include/node")')"
    fi
    [[ -f "$INCLUDE/node_api.h" ]] || { echo "node_api.h not found under $INCLUDE" >&2; exit 2; }
    "$CC" -shared -fPIC -O2 -Wall -Wextra -Werror -I "$INCLUDE" "$SOURCE" -o "$OUT"
    ;;
  armeabi-v7a|x86_64|arm64-v8a)
    NDK="${ANDROID_NDK_HOME:-}"
    if [[ -z "$NDK" && -n "${ANDROID_HOME:-}" ]]; then
      NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
    fi
    [[ -n "$NDK" ]] || { echo "ANDROID_NDK_HOME is required for $ABI" >&2; exit 2; }
    case "$ABI" in
      armeabi-v7a) TRIPLE=armv7a-linux-androideabi29 ;;
      x86_64) TRIPLE=x86_64-linux-android29 ;;
      arm64-v8a) TRIPLE=aarch64-linux-android33 ;;
    esac
    [[ -n "$INCLUDE" && -f "$INCLUDE/node_api.h" ]] || { echo "pass the node include dir (node_api.h)" >&2; exit 2; }
    "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${TRIPLE}-clang" \
      -shared -fPIC -O2 -Wall -Wextra -Werror -Wl,-z,max-page-size=4096 \
      -I "$INCLUDE" "$SOURCE" -o "$OUT"
    ;;
  *)
    echo "unknown target: $ABI" >&2
    exit 2
    ;;
esac
ls -l "$OUT"
