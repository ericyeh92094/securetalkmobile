#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
ndk=${ANDROID_NDK:-$sdk/ndk/28.2.13676358}
if [[ ! -f "$ndk/build/cmake/android.toolchain.cmake" ]]; then
  echo 'Install NDK 28.2.13676358 or set ANDROID_NDK to an installed NDK.' >&2
  exit 1
fi
build="$root/build-android-arm64-v8a"
version=1.24.3
runtime="$build/$version"
mkdir -p "$runtime"
if [[ ! -f "$runtime/jni/arm64-v8a/libonnxruntime.so" ]]; then
  curl --fail --location --retry 3 \
    "https://github.com/csukuangfj/onnxruntime-libs/releases/download/v$version/onnxruntime-android-$version.zip" \
    -o "$runtime/runtime.zip"
  unzip -o -q "$runtime/runtime.zip" -d "$runtime"
  rm "$runtime/runtime.zip"
fi
export SHERPA_ONNXRUNTIME_LIB_DIR="$runtime/jni/arm64-v8a"
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$runtime/headers"
cmake -S "$root" -B "$build" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$build/install" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-21 \
  -DBUILD_SHARED_LIBS=ON -DSHERPA_ONNX_ENABLE_JNI=ON \
  -DSHERPA_ONNX_ENABLE_C_API=OFF -DSHERPA_ONNX_ENABLE_QWEN3_SUMMARY=ON \
  -DSHERPA_ONNX_ENABLE_TTS=OFF -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
  -DSHERPA_ONNX_ENABLE_PYTHON=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF \
  -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF -DSHERPA_ONNX_ENABLE_TESTS=OFF \
  -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF
cmake --build "$build" --parallel "${BUILD_JOBS:-4}"
cmake --install "$build" --strip
dest="$root/android/SherpaOnnx/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$dest"
cp "$runtime/jni/arm64-v8a/libonnxruntime.so" "$dest/"
cp "$build/install/lib/libsherpa-onnx-jni.so" "$dest/"
cp "$build/install/lib/libsherpa-onnx-qwen3-summary.so" "$dest/"
echo "Native libraries installed in $dest"
