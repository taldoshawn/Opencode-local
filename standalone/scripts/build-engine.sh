#!/usr/bin/env bash
set -euo pipefail
APP=$(cd -- "$(dirname -- "$0")/../.." && pwd)
: "${OPENCODE_SOURCE:?Set to the official v2.5.1 checkout}"
: "${ANDROID_BUN:?Set to the verified official Bun 1.4.4 Android executable}"
test "$(git -C "$OPENCODE_SOURCE" rev-parse HEAD)" = d98c6c183c72d0f9aa66108721b2a27c04936df2
mkdir -p "$OPENCODE_SOURCE/packages/cli/.android-port"
cp "$APP/standalone/engine/"*.ts "$OPENCODE_SOURCE/packages/cli/.android-port/"
(cd "$OPENCODE_SOURCE" && bun install --frozen-lockfile --ignore-scripts)
grammar_dir="$OPENCODE_SOURCE/packages/cli/.android-port/grammars"
mkdir -p "$grammar_dir"
grammar_archive="$(mktemp)"
export OPENCODE_MODELS_SNAPSHOT="$(mktemp)"
trap 'rm -f "$OPENCODE_MODELS_SNAPSHOT" "$grammar_archive"' EXIT
grammar_url="$(jq -r .syntaxGrammars.url "$APP/standalone/SOURCES.lock.json")"
grammar_hash="$(jq -r .syntaxGrammars.sha256 "$APP/standalone/SOURCES.lock.json")"
curl --fail --location --retry 2 "$grammar_url" -o "$grammar_archive"
printf '%s  %s\n' "$grammar_hash" "$grammar_archive" | sha256sum -c -
tar -xzf "$grammar_archive" -C "$grammar_dir" --strip-components=2 \
  package/out/tree-sitter-java.wasm package/out/tree-sitter-kotlin.wasm \
  package/out/tree-sitter-python.wasm package/out/tree-sitter-rust.wasm
gzip -dc "$APP/standalone/engine/models.json.gz" > "$OPENCODE_MODELS_SNAPSHOT"
ANDROID_APP="$APP" bun "$OPENCODE_SOURCE/packages/cli/.android-port/build.ts"
