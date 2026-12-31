#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
build="$root/build-ios"
version=1.17.1
runtime="$build/ios-onnxruntime/$version"
mkdir -p "$runtime"
if [[ ! -f "$runtime/onnxruntime.xcframework/ios-arm64/onnxruntime.a" ]]; then
  curl --fail --location --retry 3 \
    "https://github.com/csukuangfj/onnxruntime-libs/releases/download/v$version/onnxruntime.xcframework-$version.tar.bz2" \
    -o "$runtime/runtime.tar.bz2"
  tar -xjf "$runtime/runtime.tar.bz2" -C "$runtime"
  rm "$runtime/runtime.tar.bz2"
fi
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$runtime/onnxruntime.xcframework/Headers"
for spec in 'simulator_x86_64 SIMULATOR64' 'simulator_arm64 SIMULATORARM64' 'os64 OS64'; do
  read -r slice platform <<< "$spec"
  runtime_slice=ios-arm64_x86_64-simulator
  if [[ "$slice" == os64 ]]; then runtime_slice=ios-arm64; fi
  export SHERPA_ONNXRUNTIME_LIB_DIR="$runtime/onnxruntime.xcframework/$runtime_slice"
  cmake -S "$root" -B "$build/build/$slice" \
    -DCMAKE_TOOLCHAIN_FILE="$root/toolchains/ios.toolchain.cmake" \
    -DPLATFORM="$platform" -DDEPLOYMENT_TARGET=13.0 \
    -DENABLE_BITCODE=0 -DENABLE_ARC=1 -DENABLE_VISIBILITY=0 \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$build/install" \
    -DBUILD_SHARED_LIBS=OFF -DSHERPA_ONNX_ENABLE_C_API=ON \
    -DSHERPA_ONNX_ENABLE_QWEN3_SUMMARY=ON -DSHERPA_ONNX_ENABLE_JNI=OFF \
    -DSHERPA_ONNX_ENABLE_TTS=OFF -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
    -DSHERPA_ONNX_ENABLE_PYTHON=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF \
    -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF -DSHERPA_ONNX_ENABLE_TESTS=OFF \
    -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF
  cmake --build "$build/build/$slice" --parallel "${BUILD_JOBS:-4}"
done
cmake --install "$build/build/os64"
archives=(libkaldi-native-fbank-core.a libkissfft-float.a libsherpa-onnx-c-api.a
  libsherpa-onnx-core.a libsherpa-onnx-qwen3-summary.a libsherpa-onnx-fstfar.a
  libssentencepiece_core.a libsherpa-onnx-fst.a libsherpa-onnx-kaldifst-core.a
  libkaldi-decoder-core.a)
mkdir -p "$build/build/simulator/lib"
simulator=()
device=()
for archive in "${archives[@]}"; do
  combined="$build/build/simulator/lib/$archive"
  lipo -create "$build/build/simulator_arm64/lib/$archive" \
    "$build/build/simulator_x86_64/lib/$archive" -output "$combined"
  simulator+=("$combined")
  device+=("$build/build/os64/lib/$archive")
done
libtool -static -o "$build/build/simulator/libsherpa-onnx.a" "${simulator[@]}"
libtool -static -o "$build/build/os64/libsherpa-onnx.a" "${device[@]}"
rm -rf "$build/sherpa-onnx.xcframework"
xcodebuild -create-xcframework \
  -library "$build/build/os64/libsherpa-onnx.a" -headers "$build/install/include" \
  -library "$build/build/simulator/libsherpa-onnx.a" -headers "$build/install/include" \
  -output "$build/sherpa-onnx.xcframework"
