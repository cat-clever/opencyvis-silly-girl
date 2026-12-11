#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles the mihomo Go c-shared bridge into android/app/src/main/jniLibs/<abi>/libmihomo.so.
# Requires: Go 1.23+, Android NDK (set ANDROID_NDK_HOME or NDK_HOME).

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
JNI_LIBS_DIR="$(cd "$SCRIPT_DIR/../app/src/main/jniLibs" && pwd)"

NDK="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
if [ -z "$NDK" ]; then
    echo "Error: Set ANDROID_NDK_HOME (or NDK_HOME) to your Android NDK path." >&2
    exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_ARCH="$(uname -m)"
if [ "$HOST_OS" = "darwin" ]; then
    TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64"
else
    TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
fi

API_LEVEL="${ANDROID_API_LEVEL:-30}"
ABIS="${TARGET_ABIS:-arm64-v8a}"

cd "$SCRIPT_DIR"
go mod tidy
MIHOMO_VERSION="$(go list -m -f '{{.Version}}' github.com/metacubex/mihomo 2>/dev/null || true)"
MIHOMO_VERSION="${MIHOMO_VERSION:-v1.19.29}"
MIHOMO_DIR="$(go list -m -f '{{.Dir}}' github.com/metacubex/mihomo 2>/dev/null || true)"
echo "Resolved mihomo version: $MIHOMO_VERSION"

OVERLAY_TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$OVERLAY_TMP_DIR"' EXIT
MODFILE_FLAGS=()
if [ -n "$MIHOMO_DIR" ] && [ -f "$SCRIPT_DIR/patches/prepare_openvpn_complzo_overlay.py" ] && command -v python3 >/dev/null 2>&1; then
    PATCHED_MIHOMO_DIR="$(python3 "$SCRIPT_DIR/patches/prepare_openvpn_complzo_overlay.py" "$MIHOMO_DIR" "$OVERLAY_TMP_DIR" || true)"
    if [ -n "$PATCHED_MIHOMO_DIR" ] && [ -d "$PATCHED_MIHOMO_DIR" ]; then
        cp "$SCRIPT_DIR/go.mod" "$OVERLAY_TMP_DIR/go.mod"
        [ -f "$SCRIPT_DIR/go.sum" ] && cp "$SCRIPT_DIR/go.sum" "$OVERLAY_TMP_DIR/go.sum"
        printf '\nreplace github.com/metacubex/mihomo => %s\n' "$PATCHED_MIHOMO_DIR" >> "$OVERLAY_TMP_DIR/go.mod"
        MODFILE_FLAGS=(-modfile="$OVERLAY_TMP_DIR/go.mod")
        echo "Using temporary patched modfile: $OVERLAY_TMP_DIR/go.mod"
    fi
fi

for ABI in $ABIS; do
    case "$ABI" in
        arm64-v8a)
            GOARCH="arm64"
            CC_BIN="$TOOLCHAIN/bin/aarch64-linux-android${API_LEVEL}-clang"
            ;;
        armeabi-v7a)
            GOARCH="arm"
            CC_BIN="$TOOLCHAIN/bin/armv7a-linux-androideabi${API_LEVEL}-clang"
            ;;
        x86_64)
            GOARCH="amd64"
            CC_BIN="$TOOLCHAIN/bin/x86_64-linux-android${API_LEVEL}-clang"
            ;;
        *)
            echo "Unsupported ABI: $ABI" >&2
            exit 1
            ;;
    esac

    OUT_DIR="$JNI_LIBS_DIR/$ABI"
    mkdir -p "$OUT_DIR"
    echo "Building libmihomo.so for $ABI (GOARCH=$GOARCH, CC=$CC_BIN)..."

    CGO_ENABLED=1 \
    GOOS=android \
    GOARCH="$GOARCH" \
    CC="$CC_BIN" \
    go build \
        ${MODFILE_FLAGS[@]+"${MODFILE_FLAGS[@]}"} \
        -tags "with_gvisor,cmfa" \
        -trimpath \
        -ldflags "-s -w -checklinkname=0 -X 'github.com/metacubex/mihomo/constant.Version=${MIHOMO_VERSION}'" \
        -buildmode=c-shared \
        -o "$OUT_DIR/libmihomo.so" \
        .

    rm -f "$OUT_DIR/libmihomo.h"
    echo "Built: $OUT_DIR/libmihomo.so"
done
