package com.securetalk_android.app

import com.k2fsa.sherpa.onnx.*

private const val SENSE_VOICE_SMALL_MODEL_DIR = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
private const val SILERO_VAD_MODEL = "silero_vad.onnx"
const val DEFAULT_SENSE_VOICE_SMALL_MODEL = "$SENSE_VOICE_SMALL_MODEL_DIR/model.int8.onnx"
const val DEFAULT_SENSE_VOICE_SMALL_TOKENS = "$SENSE_VOICE_SMALL_MODEL_DIR/tokens.txt"
const val FLAT_SENSE_VOICE_SMALL_MODEL = "model.int8.onnx"
const val FLAT_SENSE_VOICE_SMALL_TOKENS = "tokens.txt"

fun getDefaultSenseVoiceNumThreads(): Int {
    return maxOf(1, minOf(Runtime.getRuntime().availableProcessors(), 4))
}

fun getSenseVoiceSmallModelConfig(
    model: String = DEFAULT_SENSE_VOICE_SMALL_MODEL,
    tokens: String = DEFAULT_SENSE_VOICE_SMALL_TOKENS,
    language: String = "",
    useInverseTextNormalization: Boolean = true,
    numThreads: Int = getDefaultSenseVoiceNumThreads(),
    provider: String = "cpu",
    debug: Boolean = false,
): OfflineModelConfig {
    return OfflineModelConfig(
        senseVoice = OfflineSenseVoiceModelConfig(
            model = model,
            language = language,
            useInverseTextNormalization = useInverseTextNormalization,
        ),
        tokens = tokens,
        numThreads = numThreads,
        provider = provider,
        debug = debug,
        modelType = "sense_voice",
    )
}

fun getSenseVoiceSmallRecognizerConfig(
    sampleRate: Int = 16000,
    model: String = DEFAULT_SENSE_VOICE_SMALL_MODEL,
    tokens: String = DEFAULT_SENSE_VOICE_SMALL_TOKENS,
    language: String = "",
    useInverseTextNormalization: Boolean = true,
): OfflineRecognizerConfig {
    return OfflineRecognizerConfig(
        featConfig = getFeatureConfig(sampleRate = sampleRate, featureDim = 80),
        modelConfig = getSenseVoiceSmallModelConfig(
            model = model,
            tokens = tokens,
            language = language,
            useInverseTextNormalization = useInverseTextNormalization,
        ),
        decodingMethod = "greedy_search",
    )
}

fun getSileroVadForSenseVoiceConfig(): VadModelConfig {
    return VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = SILERO_VAD_MODEL,
            threshold = 0.5f,
            minSilenceDuration = 0.25f,
            minSpeechDuration = 0.25f,
            windowSize = 512,
            maxSpeechDuration = 5.0f,
        ),
        sampleRate = 16000,
        numThreads = 1,
        provider = "cpu",
        debug = false,
    )
}

/**
 * VAD tuning optimized for the BiDi conversation mode.
 *
 * In BiDi we route each utterance to a left/right panel based on the ASR
 * language / script it produces. To reduce cases where a single VAD segment
 * contains speech from two speakers using different languages, we:
 *
 *  - Shorten `minSilenceDuration` so a short breath / pause between speakers
 *    reliably ends the current segment.
 *  - Raise `threshold` slightly so quieter background noise between speakers
 *    doesn't keep the segment "open".
 *  - Shrink `maxSpeechDuration` so long turns still get broken into smaller
 *    chunks -- each of which is likelier to be a single language, giving
 *    SenseVoice a cleaner per-chunk language prediction.
 *  - Shorten `minSpeechDuration` so short interjections (e.g. "はい", "OK")
 *    still register as their own segment instead of being dropped.
 */
fun getSileroVadForSenseVoiceBidiConfig(): VadModelConfig {
    return VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = SILERO_VAD_MODEL,
            threshold = 0.55f,
            minSilenceDuration = 0.15f,
            minSpeechDuration = 0.15f,
            windowSize = 512,
            maxSpeechDuration = 3.0f,
        ),
        sampleRate = 16000,
        numThreads = 1,
        provider = "cpu",
        debug = false,
    )
}

