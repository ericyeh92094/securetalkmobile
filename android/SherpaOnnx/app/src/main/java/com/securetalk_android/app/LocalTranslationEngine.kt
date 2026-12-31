package com.securetalk_android.app

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

data class TranslationOutput(val text: String, val translated: Boolean)

/**
 * Replaceable translation adapter for the Android SecureTalk port.
 *
 * Uses ML Kit's on-device Translation API. The first translation for a language
 * pair downloads that model to the device; later translations run locally.
 */
object LocalTranslationEngine {
	private val downloadConditions = DownloadConditions.Builder().build()
	private val translators = mutableMapOf<Pair<String, String>, Translator>()
	@Volatile private var isClosed = false

	fun translate(
		text: String,
		source: AsrLanguage,
		target: TargetLanguage,
		onResult: (TranslationOutput) -> Unit,
	) {
		val clean = text.trim()
		if (clean.isEmpty()) {
			onResult(TranslationOutput("", translated = true))
			return
		}
		if (isClosed) {
			onResult(TranslationOutput(clean, translated = false))
			return
		}
		if (target.matches(source)) {
			onResult(TranslationOutput(ChineseTextConverter.toTraditional(clean), translated = true))
			return
		}

		val sourceLanguage = source.toMlKitLanguage()
		val targetLanguage = target.toMlKitLanguage()
		if (sourceLanguage == null) {
			onResult(
				TranslationOutput(
					ChineseTextConverter.toTraditional("⚠️ Unsupported translation pair: ${source.displayName} → ${target.displayName}.\n$clean"),
					translated = false,
				)
			)
			return
		}

		val translator = getTranslator(sourceLanguage, targetLanguage)
		translator.downloadModelIfNeeded(downloadConditions)
			.addOnSuccessListener {
				if (isClosed) return@addOnSuccessListener
				translator.translate(clean)
					.addOnSuccessListener { translated ->
						if (isClosed) return@addOnSuccessListener
						onResult(TranslationOutput(ChineseTextConverter.toTraditional(translated), translated = true))
					}
					.addOnFailureListener { error ->
						onResult(clean.failureOutput(source, target, error))
					}
			}
			.addOnFailureListener { error ->
				onResult(clean.failureOutput(source, target, error))
			}
	}

	fun close() {
		synchronized(translators) {
			isClosed = true
			translators.values.forEach { it.close() }
			translators.clear()
		}
	}

	fun reset() {
		synchronized(translators) {
			isClosed = false
		}
	}

	private fun getTranslator(sourceLanguage: String, targetLanguage: String): Translator {
		val key = sourceLanguage to targetLanguage
		return synchronized(translators) {
			translators.getOrPut(key) {
				val options = TranslatorOptions.Builder()
					.setSourceLanguage(sourceLanguage)
					.setTargetLanguage(targetLanguage)
					.build()
				Translation.getClient(options)
			}
		}
	}

	private fun AsrLanguage.toMlKitLanguage(): String? = when (this) {
		AsrLanguage.ZH, AsrLanguage.YUE -> TranslateLanguage.CHINESE
		AsrLanguage.EN -> TranslateLanguage.ENGLISH
		AsrLanguage.JA -> TranslateLanguage.JAPANESE
		AsrLanguage.KO -> TranslateLanguage.KOREAN
		AsrLanguage.UNKNOWN -> null
	}

	private fun TargetLanguage.toMlKitLanguage(): String = when (this) {
		TargetLanguage.CHINESE_TRADITIONAL -> TranslateLanguage.CHINESE
		TargetLanguage.ENGLISH -> TranslateLanguage.ENGLISH
		TargetLanguage.JAPANESE -> TranslateLanguage.JAPANESE
		TargetLanguage.KOREAN -> TranslateLanguage.KOREAN
	}

	private fun String.failureOutput(
		source: AsrLanguage,
		target: TargetLanguage,
		error: Exception,
	): TranslationOutput {
		val reason = error.localizedMessage ?: error.javaClass.simpleName
		return TranslationOutput(
			ChineseTextConverter.toTraditional("⚠️ Translation unavailable (${source.displayName} → ${target.displayName}): $reason\n$this"),
			translated = false,
		)
	}
}

