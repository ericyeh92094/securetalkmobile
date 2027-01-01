# SecureTalkAndroid

This Android sample ports the iOS SecureTalk ASR screens into one native activity:

- **Offline ASR**: choose a PCM/float WAV file, resample to 16 kHz, split with Silero VAD, and decode locally with SenseVoice.
- **Offline summary**: after offline ASR completes, tap **Generate summary** to summarize the transcript locally with Qwen3 Summary.
- **Realtime**: microphone ASR with simulated streaming partials and finalized utterances.
- **BiDi**: microphone ASR routed into two panels by SenseVoice language tags/script detection:
  - Chinese/Cantonese/Korean
  - English/Japanese

## Translation note

The reviewed iOS app uses Apple's Translation framework. This Android project uses `LocalTranslationEngine` as the replaceable Android translation adapter. The current adapter is backed by ML Kit on-device Translation for Chinese, English, Japanese, and Korean. The first cross-language request for a language pair downloads that model to the Android device; later requests run locally. Keep the device online for first use or pre-download models in your own setup if you need fully offline demos from launch.

## Build

Run `bash build-android-arm64-v8a.sh` from the repository root first to
build and install the three native libraries. Then download and stage the
version-pinned MIT model bundle with
`python3 scripts/install-model-bundle.py --version 1.0.0` from the root. To use
your own compatible model files instead, follow [MODELS.md](../../docs/MODELS.md).
See [the mobile build guide](../../docs/BUILDING.md) for SDK/JDK requirements.

The engine source is bundled under root `sherpa-onnx/`; no additional clone or
submodule setup is required. The root script compiles the engine JNI and C
summary backend and obtains ONNX Runtime prebuilt. Gradle only compiles the app
summary JNI bridge and packages the supplied libraries. After editing engine
source, rerun the root script before rebuilding the app to avoid stale `jniLibs`.
See [source architecture](../../docs/ARCHITECTURE.md) for the full linkage.

Then run from this Android project directory:

```zsh
./gradlew :app:assembleDebug
```

Only `arm64-v8a` is supported. A debug APK includes the prepared ASR assets
directly so it can be run from Android Studio without Play Asset Delivery.
This increases the APK size; if the model files have not been prepared, ASR
will still be unavailable. Qwen3 summary models are not included in the debug
APK. To test those, use an AAB with bundletool local testing or Play testing,
and verify asset delivery on the device. By default, release builds continue to
use the install-time `asr_assets`, `qwen3_assets_1`, and `qwen3_assets_2` packs.

To exclude the Qwen3 asset packs from a development bundle, build with:

```zsh
./gradlew :app:bundleDebug -PincludeQwen3SummaryAssets=false
```

## Assets expected

- `asr_assets/src/main/assets/`: `model.int8.onnx`, `silero_vad.onnx`,
  `tokens.txt`, and the compatibility alias `tokens 2.txt`.
- `qwen3_assets_1/src/main/assets/qwen3/`: `small.bin.part_aa`,
  `small.bin.tokenizer`, and `small.bin.template*`.
- `qwen3_assets_2/src/main/assets/qwen3/`: `small.bin.part_ab`.

Model payloads are intentionally excluded from Git. Sources, licensing and
checksums are described in [MODELS.md](../../docs/MODELS.md).

For signing, copy `keystore.properties.template` to `keystore.properties`
and supply your own keystore. Neither secrets nor signed build artifacts
belong in this repository.

