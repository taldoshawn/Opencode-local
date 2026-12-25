#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp"
mkdir downloads110
download_bun() {
  local package="bun-linux-$1"
  curl --retry 3 -fsSL "https://registry.npmjs.org/@oven/$package/-/$package-1.4.4.tgz" |
    tar -xzO package/bin/bun > "downloads110/bun-$2"
  chmod 700 "downloads110/bun-$2"
}
download_bun x64 x64
echo '10702245766b225e70bbf6235fd6b47214fd94b4760d00ffaed8ab0df57ac235  downloads110/bun-x64' | sha256sum -c -
case "${1:-}" in
  --host-test|--host-build)
    python3 "$here/relink.py"
    cp "$here/build.ts" engine110/
    (cd engine110 && ../downloads110/bun-x64 build.ts --host)
    test -x engine110/oc-host
    if [[ "$1" == --host-build ]]; then
      [[ "${OC_HOST_OUTPUT:?Use an absolute path}" == /* ]]
      install -m 700 engine110/oc-host "$OC_HOST_OUTPUT"
      exit
    fi
    mkdir host
    ln -s ../engine110/oc-host host/libopencode.so
    gcc -shared -fPIC -O2 "$root/standalone/native/pty.c" -o host/libocpty.so -lutil
    jar=org/json/json/20240303/json-20240303.jar
    curl --retry 2 -fsSLo json.jar "https://maven-central.storage-download.googleapis.com/maven2/$jar" ||
      curl --retry 3 -fsSLo json.jar "https://repo.maven.apache.org/maven2/$jar"
    echo '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  json.jar' | sha256sum -c -
    curl --retry 3 -fsSLo kotlin.zip https://github.com/JetBrains/kotlin/releases/download/v2.2.21/kotlin-compiler-2.2.21.zip
    echo 'a623871f1cd9c938946948b70ef9170879f0758043885bbd30c32f024e511714  kotlin.zip' | sha256sum -c -
    unzip -q kotlin.zip
    local_src="$root/app/src/main/kotlin/ai/opencode/app/local"
    kotlinc/bin/kotlinc -classpath json.jar "$local_src"/{LocalAgentFiles,LocalFiles,JailbreakInstructions}.kt \
      "$root/standalone/tests/HostAgents.kt" -d agents.jar
    kotlinc/bin/kotlin -classpath json.jar:agents.jar ai.opencode.app.local.HostAgentsKt settings
    python3 "$root/standalone/tests/host-tools.py" --native-dir "$tmp/host" review --coordinator-fixture settings/runtime-agents.json
    python3 "$root/standalone/tests/host-tools.py" --native-dir "$tmp/host" review --coordinator-fixture settings/runtime-agents.json --cancel-child
    python3 "$root/standalone/tests/host-tools.py" --native-dir "$tmp/host" permissions
    python3 "$root/standalone/tests/host-tools.py" --native-dir "$tmp/host" project_managed
    ;;
  "")
    test -s "$root/app/src/main/jniLibs/arm64-v8a/libcodex.so"
    download_bun aarch64-android arm
    bash "$here/rebuild.sh" "$tmp/downloads110"
    ;;
  *) exit 2 ;;
esac
