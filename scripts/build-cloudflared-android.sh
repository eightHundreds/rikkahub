#!/usr/bin/env bash
# Builds cloudflared for Android arm64 and installs as a JNI-packaged executable.
# Requires: git, Go >= 1.24
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JNI_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
OUTPUT="$JNI_DIR/libcloudflared.so"
BUILD_DIR="${TMPDIR:-/tmp}/rikkahub-cloudflared-build"
TAG="${CLOUDFLARED_TAG:-2025.11.1}"

mkdir -p "$JNI_DIR" "$BUILD_DIR"

if [[ ! -d "$BUILD_DIR/cloudflared" ]]; then
  git clone --depth 1 --branch "$TAG" https://github.com/cloudflare/cloudflared.git "$BUILD_DIR/cloudflared"
else
  git -C "$BUILD_DIR/cloudflared" fetch --depth 1 origin "refs/tags/$TAG" 2>/dev/null || true
  git -C "$BUILD_DIR/cloudflared" checkout "$TAG"
fi

export GOTOOLCHAIN=local
export CGO_ENABLED=0

echo "Building cloudflared $TAG for android/arm64..."
(cd "$BUILD_DIR/cloudflared" && GOOS=android GOARCH=arm64 \
  go build -trimpath -ldflags="-s -w" -o "$OUTPUT" ./cmd/cloudflared)

chmod +x "$OUTPUT"
ls -lh "$OUTPUT"
echo "Done. Installed at app/src/main/jniLibs/arm64-v8a/libcloudflared.so"
echo "Rebuild and reinstall the app (uninstall old APK if native lib was missing)."
