# SecureTalk Mobile

Native iOS and Android applications for on-device speech recognition,
translation, and Qwen3 transcript summaries, based on sherpa-onnx.

Only **iOS** and **Android (arm64-v8a)** are supported by this repository.
Models, signing credentials, native binaries, and build outputs are not
stored in Git.

## Relationship to sherpa-onnx

This is a mobile-focused derivative of **sherpa-onnx v1.13.1**, not a standalone
app that downloads the sherpa engine during its build. The engine source is
tracked directly in `sherpa-onnx/` in this repository; there are no submodules.
Clone this repository once to obtain both applications and their native source.
The native build scripts compile that source. **ONNX Runtime is different:**
the scripts download versioned prebuilt runtime libraries.

Pushing to this repository does not synchronize changes to or from k2-fsa.
See [source architecture](docs/ARCHITECTURE.md) and
[upstream maintenance](docs/UPSTREAM.md) for the integration contract.

## Start developing

1. Run `git clone --depth 1 https://github.com/ericyeh92094/securetalkmobile.git`.
   Omit `--depth 1` only if the full upstream history is needed.
2. Follow [BUILDING.md](docs/BUILDING.md) to install platform tools and build
   the native libraries.
3. Download and stage the MIT model bundle with
   `python3 scripts/install-model-bundle.py --version 1.0.0`, or supply your
   own checksum-compatible files as described in [MODELS.md](docs/MODELS.md).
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

## Guides

| Task | Guide |
| --- | --- |
| Understand source ownership and native/app linkage | [ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| Build from a fresh clone or rebuild native changes | [BUILDING.md](docs/BUILDING.md) |
| Download, verify and stage model assets | [MODELS.md](docs/MODELS.md) |
| Update the bundled sherpa engine | [UPSTREAM.md](docs/UPSTREAM.md) |
| Understand existing validation limits | [VALIDATION.md](docs/VALIDATION.md) |
| Understand why upstream directories were pruned | [RESTRUCTURE.md](docs/RESTRUCTURE.md) |

## Contributing

Run `python3 scripts/check-repository.py` before submitting changes.
Do not commit models, keystores, local SDK paths, or application packages.
After modifying native source, rebuild with the platform script **before**
building the app. Gradle and Xcode do not automatically rebuild the bundled
sherpa engine. See [the contribution checklist](CONTRIBUTING.md).
Build and verify the affected platform; device testing is required for audio,
translation downloads, overlays, and Play Asset Delivery.

## Attribution

The native engine and interfaces derive from
[k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx).
Existing copyright notices and the [Apache-2.0 license](LICENSE) are retained.
The Qwen backend derives from `qwen3.c/runq.c`; see its source notices.
The downloadable model bundle is separately declared MIT; see
[`docs/MODEL-BUNDLE-NOTICE.txt`](docs/MODEL-BUNDLE-NOTICE.txt).
`CHANGELOG.md` retains upstream release history, not the mobile app version.

See [RESTRUCTURE.md](docs/RESTRUCTURE.md) for the scope of this fork.
