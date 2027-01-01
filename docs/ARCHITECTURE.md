# Source architecture and native integration

[Repository home](../README.md) · [Build guide](BUILDING.md) · [Upstream guide](UPSTREAM.md)

## Source tree contract

SecureTalk Mobile keeps the engine and applications in one repository. The
`sherpa-onnx/` directory is ordinary tracked source, not a submodule or a second
checkout. GitHub fork metadata and local Git remotes do not affect compilation.

| Path | Responsibility |
| --- | --- |
| `CMakeLists.txt` | Native build root, options and dependency integration |
| `sherpa-onnx/csrc/` | Bundled C++ recognition/VAD engine; `sherpa-onnx-core` static target |
| `sherpa-onnx/c-api/` | C interface used by iOS |
| `sherpa-onnx/jni/` | Engine JNI implementation used by Android |
| `sherpa-onnx/kotlin-api/` | Bundled Kotlin interface sources; review alongside JNI changes |
| `sherpa-onnx/qwen3-summary/` | SecureTalk's independent C summary backend |
| `cmake/`, `toolchains/` | Native dependency fetching/imports and toolchains |
| `scripts/` and root `build-*.sh` | Native orchestration and asset tooling |
| `android/SherpaOnnx/` | Android app, local Kotlin APIs, Qwen JNI bridge and asset packs |
| `ios-swift/SecureTalkiOS/` | iOS app, broadcast extension and Swift/C bridge |
| `.github/workflows/` | Source checks and platform compile validation |
| `docs/` | Build, models, maintenance and validation guides |

Keep these paths stable. Native includes, the iOS bridging header, Xcode
references and Android CMake imports depend on their relative layout. Renaming
the outer checkout directory is supported; moving inner directories requires
coordinated build changes.

## Android: native build first, app build second

1. `build-android-arm64-v8a.sh` invokes `scripts/build-native-android.sh`.
2. The script obtains ONNX Runtime 1.24.3 headers and Android shared libraries.
   `cmake/onnxruntime.cmake` imports them using the exported
   `SHERPA_ONNXRUNTIME_INCLUDE_DIR` and `SHERPA_ONNXRUNTIME_LIB_DIR`.
3. Root CMake cross-compiles with NDK 28.2.13676358, arm64-v8a, API 21 and JNI
   enabled. `sherpa-onnx-core` is static even with `BUILD_SHARED_LIBS=ON`;
   the engine JNI shared library links the core and its dependencies.
4. The script installs native outputs and copies three shared libraries into
   `android/SherpaOnnx/app/src/main/jniLibs/arm64-v8a/`.
5. Gradle builds `app/src/main/cpp/qwen3_summary_jni.cc` as a fourth library,
   importing the already-built summary backend. It packages the native
   libraries for the app's arm64-v8a ABI.

| Library | Producer | Consumer |
| --- | --- | --- |
| `libonnxruntime.so` | Downloaded prebuilt archive | Engine JNI dependency |
| `libsherpa-onnx-jni.so` | Root CMake: engine core + JNI source | Kotlin recognition/VAD APIs |
| `libsherpa-onnx-qwen3-summary.so` | Root CMake: C summary source | App summary JNI bridge |
| `libsherpa-onnx-qwen3-summary-jni.so` | Gradle externalNativeBuild | `Qwen3Summary.kt` |

Recognition APIs load `sherpa-onnx-jni` with `System.loadLibrary`. Their external
methods map to `Java_com_k2fsa_sherpa_onnx_*` exports. Summary APIs load the
summary backend and app bridge, which calls the backend's C API. Package/class
names, native method signatures and reflected configuration fields must remain
compatible with the native code and release shrinker rules.

**Gradle's externalNativeBuild does not compile the sherpa engine.** Its CMake
project only builds the app summary bridge. Native engine changes require the
root build script again; an app-only rebuild can otherwise package stale `.so`
files. Running only `cmake --build` also does not refresh app `jniLibs` copies.

## iOS: source to static XCFramework

`build-ios.sh` invokes `scripts/build-native-ios.sh`. Root CMake builds the C++
core, C API and summary backend for device arm64 and simulator arm64/x86_64.
The script combines static archives into `build-ios/sherpa-onnx.xcframework`.

Xcode references that generated XCFramework and the separately downloaded
ONNX Runtime 1.17.1 XCFramework. `Native/SherpaOnnx-Bridging-Header.h` exposes
the bundled C API and summary headers to Swift; `Native/SherpaOnnx.swift`
wraps engine calls. Xcode does not invoke the native build script automatically.
Rebuild the XCFramework after native source/API changes, then rebuild the app.

## What belongs in GitHub

Commit engine/application source, headers, CMake files, build scripts, Gradle
wrapper, resource definitions and documentation. Do not commit generated
libraries/XCFrameworks, model payloads, APK/AAB/IPA files, caches, local SDK paths
or signing material. Empty asset markers keep expected directories discoverable.

Both native build scripts download prebuilt ONNX Runtime; they do not compile
ONNX Runtime source. Other dependencies are handled by `cmake/`. First builds
need network access. Models are supplied separately via [MODELS.md](MODELS.md).

The bundled engine snapshot is controlled by this repository's commits.
Upstream updates are explicit maintenance work, not a clone/build-time action.
