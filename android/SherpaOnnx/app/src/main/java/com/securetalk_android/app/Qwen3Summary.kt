package com.securetalk_android.app

data class Qwen3SummaryConfig(
	var modelPath: String,
	var tokenizerPath: String = "",
	var templateBasePath: String = "",
	var contextLength: Int = 4096,
	var maxNewTokens: Int = 512,
	var numThreads: Int = maxOf(1, minOf(Runtime.getRuntime().availableProcessors(), 4)),
	var temperature: Float = 0.0f,
	var topP: Float = 1.0f,
	var seed: Long = 42L,
	var enableThinking: Boolean = false,
	var debug: Boolean = false,
)

data class Qwen3SummaryRequest(
	var text: String,
	var systemPrompt: String = "",
	var instruction: String = DEFAULT_QWEN3_SUMMARY_INSTRUCTION,
	var maxNewTokens: Int = 512,
	var temperature: Float = 0.0f,
	var topP: Float = 1.0f,
	var seed: Long = 42L,
)

data class Qwen3SummaryResult(
	val text: String,
	val finishReason: Int,
	val promptTokens: Int,
	val generatedTokens: Int,
	val errorCode: Int,
	val errorMessage: String,
	val elapsedMs: Double,
)

interface Qwen3SummaryProgressCallback {
	fun onProgress(phase: Int, current: Int, total: Int, piece: String?): Boolean
}

class Qwen3Summary(config: Qwen3SummaryConfig) {
	private var ptr: Long = newFromFile(config)

	init {
		require(ptr != 0L) { "Failed to create Qwen3 summary. Check model, tokenizer, and template files." }
	}

	protected fun finalize() {
		if (ptr != 0L) {
			delete(ptr)
			ptr = 0L
		}
	}

	fun release() = finalize()

	fun generate(request: Qwen3SummaryRequest): Qwen3SummaryResult {
		check(ptr != 0L) { "Qwen3 summary has been released" }
		return generate(ptr, request)
	}

	fun generate(
		request: Qwen3SummaryRequest,
		callback: Qwen3SummaryProgressCallback,
	): Qwen3SummaryResult {
		check(ptr != 0L) { "Qwen3 summary has been released" }
		return generateWithProgress(ptr, request, callback)
	}

	fun cancel() {
		if (ptr != 0L) cancel(ptr)
	}

	private external fun newFromFile(config: Qwen3SummaryConfig): Long
	private external fun delete(ptr: Long)
	private external fun generate(ptr: Long, request: Qwen3SummaryRequest): Qwen3SummaryResult
	private external fun generateWithProgress(
		ptr: Long,
		request: Qwen3SummaryRequest,
		callback: Qwen3SummaryProgressCallback,
	): Qwen3SummaryResult
	private external fun cancel(ptr: Long)

	companion object {
		init {
			System.loadLibrary("sherpa-onnx-qwen3-summary")
			System.loadLibrary("sherpa-onnx-qwen3-summary-jni")
		}
	}
}

const val QWEN3_SUMMARY_PHASE_RENDER_PROMPT = 0
const val QWEN3_SUMMARY_PHASE_TOKENIZE = 1
const val QWEN3_SUMMARY_PHASE_PREFILL = 2
const val QWEN3_SUMMARY_PHASE_GENERATE = 3
const val QWEN3_SUMMARY_PHASE_FINISH = 4

const val QWEN3_SUMMARY_FINISH_ERROR = 3

const val DEFAULT_QWEN3_SUMMARY_INSTRUCTION =
	"你是一個中文語音紀錄總結專家，用繁體中文生成總結以及摘要，內容意義必須通順能了解，不需結尾提示進一步動作。以下是語音記錄的逐字稿:"

fun limitTranscriptForQwen3Summary(transcript: String, maxCharacters: Int = 2400): String {
	if (maxCharacters <= 0 || transcript.length <= maxCharacters) return transcript

	val headCount = maxOf(1, (maxCharacters * 0.65).toInt())
	val tailCount = maxOf(1, maxCharacters - headCount)
	return transcript.take(headCount) +
			"\n…（中間逐字稿已省略以加速本機摘要）…\n" +
			transcript.takeLast(tailCount)
}

