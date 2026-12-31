# Building SecureTalk Mobile

Run commands from the repository root unless stated otherwise. Paths are
relative to the checkout, so the outer folder may be named `securetalkmobile`.

## Requirements

- Python 3, CMake >= 3.15, curl, Git; Android additionally needs unzip.
- Android: Android Studio, JDK 21, SDK Platform 36, NDK 28.2.13676358,
  SDK CMake 3.22.1. Gradle 9.4.1 and AGP 9.2.1 are pinned by the project.
- iOS: macOS and Xcode with iOS SDKs. Xcode 26 or later is needed for the
  synchronized file groups. The app targets iOS 16.6; some features require
  newer OS versions as guarded in the app. Test your intended device/OS.

## Android

1. Install the required SDK components in Android Studio's SDK Manager.
2. Set `JAVA_HOME` to JDK 21, and `ANDROID_HOME` to your SDK directory.
   `ANDROID_NDK` may override the NDK location for the native script;
   the Gradle project uses the pinned NDK above.
3. Run `bash build-android-arm64-v8a.sh`. This downloads ONNX Runtime 1.24.3,
   builds the native core and Qwen backend, and copies three `.so` files into
   the ignored `app/src/main/jniLibs/arm64-v8a/` directory.
4. Prepare models as documented in [MODELS.md](MODELS.md).
5. Open `android/SherpaOnnx/`, or run from that directory:
   `./gradlew :app:assembleDebug`.

For a smaller ASR-only development build, prepare assets with `--asr-only`
and build with `-PincludeQwen3SummaryAssets=false`. This disables the Qwen
asset packs, not the native summary library. Without models, a debug build
can check compilation but cannot perform inference.

For releases, copy `keystore.properties.template` to `keystore.properties`
and supply your own signing values, or use the supported environment variables.
Never commit the keystore or credentials. Use `:app:bundleRelease` for AABs.
Install-time asset packs must be verified through Play testing or bundletool;
a successful raw APK build alone does not prove model delivery works.

## iOS

1. Select a full Xcode installation using `xcode-select` if necessary.
2. Run `bash build-ios.sh`. This downloads ONNX Runtime 1.17.1 and builds
   device arm64 plus simulator arm64/x86_64 into `build-ios/sherpa-onnx.xcframework`.
   The runtime stays at the versioned path referenced by the Xcode project.
3. Prepare models as documented in [MODELS.md](MODELS.md).
4. Open `ios-swift/SecureTalkiOS/SecureTalkiOS.xcodeproj`, scheme `SecureTalkiOS`.
5. For a device build, select your Apple Team for the app and broadcast extension.
   Set unique bundle IDs and register the App Group. Update both entitlements
   and the `SystemAudioConstants.swift` app-group constant together.

Simulator compile validation (after preparing models):

```sh
xcodebuild -project ios-swift/SecureTalkiOS/SecureTalkiOS.xcodeproj \
  -scheme SecureTalkiOS -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath .local/DerivedData CODE_SIGNING_ALLOWED=NO build
```

ReplayKit/system-audio behavior must be tested on a device; simulator compile
validation is not a substitute for runtime tests.

## Clean checkout verification

- Run `python3 scripts/check-repository.py` and the tests under `scripts/tests/`.
- Build native libraries and each app from a separate fresh clone.
- CMake dependencies use pinned URLs/hashes in `cmake/`; runtime archives use
  versioned release URLs. Network access is required on the first native build.
- Do not reuse CMake, Gradle, `.cxx`, or DerivedData caches after moving a checkout.
- CI validates source policy, asset tooling, native libraries, and model-free
  Android compilation. It does not download unknown-provenance Qwen weights or
  certify device inference, signing, asset delivery, or App Store readiness.
