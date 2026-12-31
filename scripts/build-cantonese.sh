#!/usr/bin/env bash
# Build the two offline recognizers for the full flavor. No model weights are bundled.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK (tested with r28c)}"
work="$PWD/build/cantonese"
out="$PWD/app/libs/cantonese"
mkdir -p "$work" "$out/assets/licenses"

# Fetch just the pinned source trees. TinyASR's repository also contains all
# language packs, so a regular clone would download over a gigabyte of weights.
tiny="$work/tinyasr"
rev=c2e03f26442ab2e4b9e14c3919a85eede2f86d84
if [[ ! -f "$tiny/.revision" || $(cat "$tiny/.revision") != "$rev" ]]; then
    git init -q "$tiny"
    git -C "$tiny" config remote.origin.url https://github.com/dkaraush/tinyasr.git
    git -C "$tiny" fetch --depth=1 --filter=blob:none origin "$rev"
    git -C "$tiny" checkout "$rev" -- Cargo.toml src include LICENSE
    echo "$rev" > "$tiny/.revision"
fi

rev=cfa237c2551a4b2d3a56ff8fe5461e3c67c51772
tc="$work/transcribe.cpp-$rev"
if [[ ! -f "$tc/.ready" ]]; then
    archive="$work/transcribe.tar.gz"
    curl -fLsS --retry 3 "https://codeload.github.com/handy-computer/transcribe.cpp/tar.gz/$rev" -o "$archive"
    echo "0f95abaac418faec34c5aa5c30b318071a84637cc3055385b0a1a30c1b109a52  $archive" | shasum -a 256 -c -
    tar xzf "$archive" -C "$work"
    touch "$tc/.ready"
fi

cp "$tiny/LICENSE" "$out/assets/licenses/tinyasr.txt"
cp "$tc/LICENSE" "$out/assets/licenses/transcribe.txt"
cp "$tc/THIRD-PARTY-LICENSES.md" "$out/assets/licenses/transcribe-dependencies.md"

build_abi() {
    local abi=$1 target=$2
    cargo build --manifest-path "$tiny/Cargo.toml" --target-dir "$work/rust" \
        --offline --release --lib --features c-api --target "$target"
    cmake -S app/src/full/cpp -B "$work/$abi" \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_static \
        -DCMAKE_BUILD_TYPE=Release -DTINYASR_DIR="$tiny" \
        -DTINYASR_LIB="$work/rust/$target/release/libtinyasr.a" -DTRANSCRIBE_DIR="$tc"
    cmake --build "$work/$abi" --target cantonese --parallel "${CMAKE_BUILD_PARALLEL_LEVEL:-4}"
    mkdir -p "$out/jniLibs/$abi"
    cp "$work/$abi/libcantonese.so" "$out/jniLibs/$abi/"
}
build_abi armeabi-v7a thumbv7neon-linux-androideabi
build_abi arm64-v8a aarch64-linux-android
# The universal APK also includes Sherpa's x86 libraries.
build_abi x86 i686-linux-android
build_abi x86_64 x86_64-linux-android
