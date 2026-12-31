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
build and install the three native libraries. Prepare model assets using
`python3 scripts/prepare-assets.py --source /path/to/models` from the root.
See [the mobile build guide](../../docs/BUILDING.md) for SDK/JDK requirements.

Then run from this Android project directory:

```zsh
./gradlew :app:assembleDebug
```

Default builds include install-time Play Asset Delivery packs: `asr_assets`,
`qwen3_assets_1`, and `qwen3_assets_2`. Only `arm64-v8a` is supported.
Do not assume a raw debug APK contains the asset packs: verify delivery on a
device, or use an AAB with bundletool local testing / Play testing.

For a smaller development APK without local Qwen3 summary assets, build with:

```zsh
./gradlew :app:assembleDebug -PincludeQwen3SummaryAssets=false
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

