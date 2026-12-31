# SecureTalk Mobile

Native iOS and Android applications for on-device speech recognition,
translation, and Qwen3 transcript summaries, based on sherpa-onnx.

Only **iOS** and **Android (arm64-v8a)** are supported by this repository.
Models, signing credentials, native binaries, and build outputs are not
stored in Git.

## Start developing

1. Run `git clone --depth 1 https://github.com/ericyeh92094/securetalkmobile.git`.
   Omit `--depth 1` only if the full upstream history is needed.
2. Follow [BUILDING.md](docs/BUILDING.md) to install platform tools and build
   the native libraries.
3. Obtain compatible models and run `scripts/prepare-assets.py` as described
   in [MODELS.md](docs/MODELS.md). Qwen model provenance/distribution is not
   yet verified; summary-enabled builds require externally supplied files.
4. Open `android/SherpaOnnx/` in Android Studio, or
   `ios-swift/SecureTalkiOS/SecureTalkiOS.xcodeproj` in Xcode.

## Repository layout

- `android/SherpaOnnx/`: Android application and Play Asset Delivery modules.
- `ios-swift/SecureTalkiOS/`: primary iOS app, broadcast extension, native bridge.
- `sherpa-onnx/`: C++ core, C API, Android JNI/Kotlin interfaces, Qwen3 C backend.
- `cmake/`, `toolchains/`: native dependency and iOS toolchain definitions.
- `scripts/`: native builds, model preparation, repository checks.
- `docs/`: build, model, and restructuring documentation.
- `.github/workflows/`: mobile-focused validation.

The inner `sherpa-onnx/` name and library names are retained for compatibility.
Native outputs remain in ignored `build-ios/` and `build-android-arm64-v8a/`.

## Contributing

Run `python3 scripts/check-repository.py` before submitting changes.
Do not commit models, keystores, local SDK paths, or application packages.
Build and verify the affected platform; device testing is required for audio,
translation downloads, overlays, and Play Asset Delivery.

## Attribution

The native engine and interfaces derive from
[k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx).
Existing copyright notices and the [Apache-2.0 license](LICENSE) are retained.
The Qwen backend derives from `qwen3.c/runq.c`; see its source notices.
Model licenses are separate from this repository's license.
`CHANGELOG.md` retains upstream release history, not the mobile app version.

See [RESTRUCTURE.md](docs/RESTRUCTURE.md) for the scope of this fork.
