#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUST_DIR="$ROOT_DIR/rust-core"
JNILIBS_DIR="$ROOT_DIR/app/src/main/jniLibs"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_HOME" ]; then
  echo "ERROR: Please set ANDROID_NDK_HOME (e.g. /path/to/android-ndk-r27c)" >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
  linux*)  PREBUILT="linux-x86_64" ;;
  darwin*) PREBUILT="darwin-x86_64" ;;
  *)       echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac

TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/$PREBUILT/bin"
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"

export CC_armv7_linux_androideabi="$TOOLCHAIN/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$TOOLCHAIN/armv7a-linux-androideabi26-clang"
export AR_armv7_linux_androideabi="$TOOLCHAIN/llvm-ar"

cd "$RUST_DIR"
echo "==> Running Rust host unit tests (cargo test)..."
cargo test

echo "==> Building arm64-v8a release .so..."
cargo build --release --target aarch64-linux-android

echo "==> Building armeabi-v7a release .so..."
cargo build --release --target armv7-linux-androideabi

mkdir -p "$JNILIBS_DIR/arm64-v8a" "$JNILIBS_DIR/armeabi-v7a"
cp "$RUST_DIR/target/aarch64-linux-android/release/liblocalai_core.so" "$JNILIBS_DIR/arm64-v8a/"
cp "$RUST_DIR/target/armv7-linux-androideabi/release/liblocalai_core.so" "$JNILIBS_DIR/armeabi-v7a/"

ls -lh "$JNILIBS_DIR/arm64-v8a/liblocalai_core.so" "$JNILIBS_DIR/armeabi-v7a/liblocalai_core.so"
echo "==> Rust native core libraries built successfully!"
