# Contributing to SecureTalk Mobile

Read [the source architecture](docs/ARCHITECTURE.md) before changing native
integration, and [the upstream guide](docs/UPSTREAM.md) before updating sherpa.
The engine is bundled source; it is not a submodule. Preserve the inner paths,
native library names, C API and JNI compatibility unless changing them together.

## Before opening a PR

From the repository root:

```sh
python3 scripts/check-repository.py
python3 -m unittest discover -s scripts/tests -v
bash -n build-ios.sh build-android-arm64-v8a.sh scripts/build-native-ios.sh scripts/build-native-android.sh
```

- For native/shared-header changes, build both supported platforms when their
  toolchains are available. Otherwise state which platform remains unverified.
- Android: run `bash build-android-arm64-v8a.sh` before Gradle. Then run
  `./gradlew :app:assembleDebug -PincludeQwen3SummaryAssets=false` from
  `android/SherpaOnnx/`. This is a model-free compile check if no models are
  prepared, not an inference test.
- iOS: run `bash build-ios.sh` before Xcode. Follow [BUILDING.md](docs/BUILDING.md)
  for app build requirements and simulator compile validation.
- JNI/C API changes must be reflected in Kotlin/Swift wrappers and any release
  shrinker rules. Confirm the app uses freshly built libraries.
- Verify changed audio, translations, overlays, summaries and asset delivery
  on appropriate devices. Report missing models or unavailable device tests.
- Update the affected guides when paths, dependencies or build steps change.

## Commit only source and configuration

Do not stage models, generated native libraries/XCFrameworks, app packages,
build caches, SDK paths, keystores, signing profiles or credentials. Commit
the Gradle wrapper and source resource definitions. Keep license notices and
upstream attribution. Model distribution permissions are independent of source
licensing; do not add unverified weights.

Inspect `git status --short`, `git diff --stat` and `git diff --cached` before
publishing. Do not include unrelated local work. Existing ignore rules are not
a historical secret scan; audit old commits separately before public release.

## Describe validation accurately

Include the affected source areas, native/runtime versions, commands run and
results in the PR. Separate native compilation, app compilation, installation,
inference and asset delivery results. GitHub CI checks source policy, native
builds and model-free Android compilation; it does not certify inference,
signing, store readiness or full iOS application behavior.
