#!/bin/bash
#
# Builds app/remotegocryptfs/build/arm64-v8a/libremotegocryptfs.so, the Go
# remote gocryptfs engine used by RemoteGocryptfsVolume.
#
# Must be executed inside the Microsandbox dev sandbox together with the NDK 26+
# toolchain (see AGENTS.md):
#
#   msb exec MyDroidFS-dev -- /bin/bash -lc \
#     'export ANDROID_NDK_HOME=/opt/android-sdk/ndk/28.2.13676358; \
#      cd /workspace/DroidFS && ./x-build-native'

set -e

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "Error: \$ANDROID_NDK_HOME is not defined." >&2
  exit 1
fi

cd "$(dirname "$0")"

ABI="arm64-v8a"
CFN="aarch64-linux-android21-clang"
NDK_BIN_PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"

# libgocryptfs ships prebuilt OpenSSL headers and a static libcrypto for the
# supported ABI; stupidgcm links against it (same as libgocryptfs/build.sh).
OPENSSL_INCLUDE="../libgocryptfs/include/$ABI"
OPENSSL_LIB="../libgocryptfs/lib/$ABI"

if [ ! -d "$OPENSSL_INCLUDE" ] || [ ! -f "$OPENSSL_LIB/libcrypto.a" ]; then
  echo "Error: prebuilt OpenSSL for $ABI is missing, build libgocryptfs first." >&2
  exit 1
fi

export CC="$NDK_BIN_PATH/$CFN"
export CXX="$NDK_BIN_PATH/$CFN++"
export CGO_ENABLED=1
export GOOS=android
export GOARCH=arm64
export CGO_CFLAGS="-I ${PWD}/$OPENSSL_INCLUDE"
export CGO_LDFLAGS="-Wl,-soname=libremotegocryptfs.so -L${PWD}/$OPENSSL_LIB"

mkdir -p "build/$ABI"
go build -o "build/$ABI/libremotegocryptfs.so" -buildmode=c-shared .

echo "built build/$ABI/libremotegocryptfs.so"
