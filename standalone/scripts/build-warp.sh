#!/usr/bin/env bash
# Rebuild installer WARP components for the standalone Android UID. Never executes instalar-termux.
set -euo pipefail
PROJECT="$(cd "$(dirname "$0")/../.." && pwd)"
ABI="${1:-arm64-v8a}"
case "$ABI" in
  arm64-v8a) GOARCH=arm64; TRIPLE=aarch64-linux-android; API=33; PAGE=16384;;
  armeabi-v7a) GOARCH=arm; TRIPLE=armv7a-linux-androideabi; API=29; PAGE=4096;;
  x86_64) GOARCH=amd64; TRIPLE=x86_64-linux-android; API=33; PAGE=16384;;
  *) exit 2;;
esac
: "${ANDROID_HOME:?Set ANDROID_HOME}"
NDK="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
export GOARCH GOOS=android CGO_ENABLED=1 GOTOOLCHAIN=go1.26.4 GOMAXPROCS=2
if [ "$GOARCH" = arm ]; then export GOARM=7; fi
export GOPATH="${WARP_GOPATH:-$PROJECT/.local/warp-go}"
export GOCACHE="$GOPATH/build-cache"
export CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${TRIPLE}${API}-clang"
export CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${TRIPLE}${API}-clang++"
GO="${GO:-go}"
mkdir -p "$PROJECT/.local/warp-sources" "$PROJECT/app/src/main/jniLibs/$ABI"
for SPEC in 'wgcf https://github.com/ViRb3/wgcf.git v2.3.1 de6bba7147dc965a1b8e4de113a709750697ccea .' 'wireproxy https://github.com/windtf/wireproxy.git v1.1.3 31a9a34498267d7fb8aeff05aba79d929b15eb39 ./cmd/wireproxy'; do
  read -r NAME URL TAG COMMIT PACKAGE <<< "$SPEC"
  SOURCE="$PROJECT/.local/warp-sources/$NAME"
  if [ ! -d "$SOURCE/.git" ]; then git clone --depth 1 --branch "$TAG" "$URL" "$SOURCE"; fi
  [ "$(git -C "$SOURCE" rev-parse HEAD)" = "$COMMIT" ]
  PATCH="$PROJECT/standalone/installer-warp/$NAME-android.patch"
  if git -C "$SOURCE" apply --check "$PATCH"; then git -C "$SOURCE" apply "$PATCH"; else git -C "$SOURCE" apply --reverse --check "$PATCH"; fi
  (cd "$SOURCE"; "$GO" build -p 2 -trimpath -buildmode=pie -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=$PAGE" -o "$PROJECT/app/src/main/jniLibs/$ABI/liboc${NAME}.so" "$PACKAGE")
done
python3 - "$PROJECT" "$ABI" <<'PY'
from pathlib import Path
import hashlib,sys
root=Path(sys.argv[1]);abi=sys.argv[2];manifest=root/f'app/src/main/assets/standalone/runtime-{abi}.properties'
lines=[x for x in manifest.read_text().splitlines() if not x.startswith(('libocwgcf.so=','libocwireproxy.so='))]
for name in ['libocwgcf.so','libocwireproxy.so']:lines.append(name+'='+hashlib.sha256((root/f'app/src/main/jniLibs/{abi}/{name}').read_bytes()).hexdigest())
manifest.write_text('\n'.join(lines)+'\n')
PY
