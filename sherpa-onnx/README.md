# Bundled native engine

This directory is tracked source inside [SecureTalk Mobile](../README.md),
derived from [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx).
It is **not** a Git submodule or a standalone build checkout. Build from the
repository root using `bash build-android-arm64-v8a.sh` or `bash build-ios.sh`.

| Directory | Role |
| --- | --- |
| `csrc/` | C++ engine and its static core target |
| `c-api/` | C API used by the iOS bridge |
| `jni/` | Android engine JNI implementation |
| `kotlin-api/` | Bundled Kotlin interface sources |
| `qwen3-summary/` | SecureTalk's independent C summary backend |

Native build configuration also lives in root `CMakeLists.txt`, `cmake/`,
`toolchains/` and `scripts/`. Do not rename this directory or replace it with
an upstream checkout: relative headers, interfaces and local additions depend
on the current layout.

Android receives generated engine libraries through app `jniLibs`; iOS links
a generated static XCFramework. Neither app build automatically recompiles
this engine. ONNX Runtime is obtained separately as a versioned prebuilt
dependency by the platform scripts.

- [Source architecture and platform linkage](../docs/ARCHITECTURE.md)
- [Build and rebuild instructions](../docs/BUILDING.md)
- [Upstream baseline and selective updates](../docs/UPSTREAM.md)
- [Contribution checklist](../CONTRIBUTING.md)

Copyright notices and the repository's [Apache-2.0 license](../LICENSE) are
retained. The mobile fork does not support the removed upstream platforms,
bindings or examples.
