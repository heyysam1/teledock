#!/bin/bash
# Build TinyASR (Telegram, Apache 2.0) for Android and stage the static
# library where the Gradle build picks it up:
#   android/app/src/main/cpp/prebuilt/arm64-v8a/libtinyasr.a
#
# Needs: Rust (rustup), the aarch64-linux-android target, and an Android
# NDK (for the linker). Set ANDROID_NDK_HOME or ANDROID_NDK_ROOT.
# Pin TINYASR_REF to a commit you have reviewed; the C API still moves.
set -euo pipefail

APP=$(cd "$(dirname "$0")/.." && pwd)
DEST="$APP/android/app/src/main/cpp/prebuilt/arm64-v8a"
WORK=${TINYASR_WORK:-$(mktemp -d)}
REF=${TINYASR_REF:-main}
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}

if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "Set ANDROID_NDK_HOME to your Android NDK directory." >&2
  exit 1
fi
command -v cargo >/dev/null || { echo "cargo not found (install rustup)." >&2; exit 1; }

rustup target add aarch64-linux-android

# Sparse, shallow clone: the repo carries every model pack (~2 GB);
# only the Rust source and C headers are needed to build the library.
if [ ! -d "$WORK/tinyasr/.git" ]; then
  git clone --depth 1 --filter=blob:none --sparse \
    https://github.com/dkaraush/tinyasr.git "$WORK/tinyasr"
fi
cd "$WORK/tinyasr"
git sparse-checkout set src include
git fetch --depth 1 origin "$REF"
git checkout --quiet FETCH_HEAD
echo "TinyASR at $(git rev-parse HEAD)"

# Point Cargo at the NDK clang for the Android target.
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt"
HOST=$(ls "$TOOLCHAIN" | head -1)
CLANG="$TOOLCHAIN/$HOST/bin/aarch64-linux-android26-clang"
mkdir -p .cargo
cat > .cargo/config.toml <<EOF
[target.aarch64-linux-android]
linker = "$CLANG"
EOF

cargo build --release --features c-api --target aarch64-linux-android

mkdir -p "$DEST"
cp target/aarch64-linux-android/release/libtinyasr.a "$DEST/"
# Keep the upstream headers beside the library for signature checks;
# the JNI bridge compiles against cpp/tinyasr_c_api.h.
cp include/tinyasr.h include/tinylid.h "$DEST/" 2>/dev/null || true
ls -lh "$DEST"
echo "Staged. The next Gradle build packages libteledock_voice.so."
