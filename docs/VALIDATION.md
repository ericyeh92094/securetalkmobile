# Restructuring validation — 2026-12-31

## Passed

- Source-only repository policy, including portable source symlink validation.
- Three asset-tool unit tests: lossless bounded splitting, invalid size rejection,
  checksum failure and dry-run without staging side effects.
- Shell syntax checks and Xcode project plist validation.
- All nine externally supplied model files matched the recorded manifest hashes.
- Android native rebuild from new, empty build caches: JNI, Qwen summary and
  ONNX Runtime libraries installed successfully.
- iOS native rebuild from new, empty build caches: device arm64 and simulator
  arm64/x86_64 combined into the XCFramework successfully.
- Independent shallow clone of the committed tree: source checks and tests passed.
- Android `:app:assembleDebug -PincludeQwen3SummaryAssets=false` succeeded in that
  clone with JDK 21. A broken WaveReader source symlink discovered by this test
  was fixed and the build rerun successfully.
- iOS `SecureTalkiOS` Debug simulator build succeeded in that clone with Xcode 27.2,
  signing disabled and the externally supplied models staged by the asset tool.

The initial shallow clone was approximately 11 MiB including its Git metadata;
the transferred source pack was approximately 2.1 MiB. Full upstream history is
retained in the original repository and is substantially larger.

## Test setup and limits

Native scripts were rebuilt in the renamed working checkout without the old
CMake caches. The independent app clone received only those generated native
libraries/frameworks, not the old build caches; native compilation was not
repeated again inside the app clone. The iOS clone additionally received models
from the external source directory using checksum validation. Android's tested
APK intentionally had no model payloads.

No device inference, live audio, translation download, ReplayKit, Play Asset
Delivery, release signing or store submission was validated. Existing Android
deprecation warnings remain. Existing source whitespace was not reformatted
as part of this restructuring.

Qwen weight provenance and redistribution permission remain unresolved.
The successful local iOS build does not imply public downloads are sufficient
to reproduce a summary-enabled app; see [MODELS.md](MODELS.md).

The mobile GitHub workflow is provided for future validation; local results
are not a claim that the remote workflow has already passed.
