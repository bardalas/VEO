#!/usr/bin/env bash
# Unpacks TDLib's Android libraries (built by .github/workflows/tdlib.yml from tdlib/td's own source) where the
# build looks for them: ARM for every build (app/src/tdlib), x86_64 for debug builds only (app/src/tdlibDebug).
# Usage: tools/tdlib.sh [tag]   (default: the newest tdlib-* release of this repository)
set -euo pipefail
cd "$(dirname "$0")/.."
TAG=${1:-$(gh release list --limit 50 --json tagName -q '[.[].tagName | select(startswith("tdlib-"))][0]')}
[ -n "$TAG" ] || { echo "no tdlib-* release yet (run the tdlib workflow)"; exit 1; }
TMP=$(mktemp -d)
gh release download "$TAG" --pattern tdlib.zip --dir "$TMP"
unzip -q "$TMP/tdlib.zip" -d "$TMP/x"
rm -rf app/src/tdlib app/src/tdlibDebug
for abi in armeabi-v7a arm64-v8a; do
  mkdir -p app/src/tdlib/jniLibs/$abi && cp "$TMP"/x/tdlib/libs/$abi/libtdjsonjava.so app/src/tdlib/jniLibs/$abi/
done
mkdir -p app/src/tdlibDebug/jniLibs/x86_64 && cp "$TMP"/x/tdlib/libs/x86_64/libtdjsonjava.so app/src/tdlibDebug/jniLibs/x86_64/
diff -q "$TMP"/x/tdlib/java/org/drinkless/tdlib/JsonClient.java app/src/main/java/org/drinkless/tdlib/JsonClient.java \
  || echo "note: JsonClient.java differs from $TAG's"
rm -rf "$TMP"
du -h app/src/tdlib/jniLibs/*/* app/src/tdlibDebug/jniLibs/*/*
echo "TDLib $TAG unpacked"
