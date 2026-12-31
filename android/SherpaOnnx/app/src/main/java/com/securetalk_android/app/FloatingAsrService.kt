package com.securetalk_android.app

import com.k2fsa.sherpa.onnx.*

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.AssetPackStateUpdateListener
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class FloatingAsrService : Service() {
    companion object {
        const val ACTION_START_MIC = "com.securetalk_android.app.action.START_FLOATING_MIC"
        const val ACTION_START_SYSTEM_AUDIO = "com.securetalk_android.app.action.START_FLOATING_SYSTEM_AUDIO"
        const val ACTION_STOP = "com.securetalk_android.app.action.STOP_FLOATING"

        const val EXTRA_MEDIA_PROJECTION_RESULT_CODE = "media_projection_result_code"
        const val EXTRA_MEDIA_PROJECTION_DATA = "media_projection_data"
        const val EXTRA_TARGET_LANGUAGE = "target_language"

        private const val NOTIFICATION_ID = 9101
        private const val CHANNEL_ID = "floating_asr"
        // Rate that the sherpa-onnx recognizer + Silero VAD run at internally.
        // All downstream code (VAD windows, timing math, feature extraction)
        // stays at this rate; we resample captured audio to it once at intake.
        private const val SAMPLE_RATE = 16000
        // Preferred AudioRecord capture rate. Most modern Android devices --
        // and in particular USB UAC microphones like the JIELI demo device --
        // run natively at 48 kHz. Capturing at the device's native rate avoids
        // Android's built-in resampler and lets us apply a proper anti-aliased
        // decimator in Kotlin before feeding the 16 kHz pipeline.
        private const val PREFERRED_CAPTURE_SAMPLE_RATE = 48000
        private const val VAD_WINDOW_SIZE = 512
        private const val MAX_LINES = 8
        private const val PRE_ROLL_WINDOWS = 10
        private const val PARTIAL_DECODE_INTERVAL_SECONDS = 0.4
        private const val PARTIAL_DECODE_MAX_SECONDS = 30.0
        private const val PARTIAL_TAIL_SECONDS = 3.0
    }

    private enum class InputSource { MIC, SYSTEM_AUDIO }
    private data class SenseVoiceAssetPaths(val model: String, val tokens: String)

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private var isUsbMicConnected = false
    private var recordingStartTimeMillis: Long = 0
    private val RECORDING_LIMIT_MILLIS = 60_000L

    private lateinit var usbMicDetector: UsbMicDetector

    private lateinit var recognizer: OfflineRecognizer
    private lateinit var vad: Vad

    private val asrExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val linesLock = Any()

    private val assetPackListener = AssetPackStateUpdateListener { state ->
        val packs = listOf("asr_assets")
        if (state.name() in packs && state.status() == AssetPackStatus.COMPLETED) {
            Log.i("FloatingAsrService", "ASR asset pack completed.")
            asrExecutor.execute { initModelsIfNeeded() }
        }
    }

    private var audioRecord: AudioRecord? = null
    private var mediaProjection: MediaProjection? = null
    private var recordingThread: Thread? = null

    // Actual AudioRecord sample rate we ended up opening (either
    // PREFERRED_CAPTURE_SAMPLE_RATE = 48000 or the SAMPLE_RATE fallback = 16000).
    private var captureSampleRate: Int = SAMPLE_RATE
    // Streaming resampler used to convert captureSampleRate → SAMPLE_RATE.
    // Null when captureSampleRate already equals SAMPLE_RATE (no work to do).
    private var captureResampler: AudioResampler? = null

    @Volatile private var isRecording = false

    private var targetLanguage = TargetLanguage.ENGLISH
    private val transcriptLines = mutableListOf<String>()
    private val translationLines = mutableListOf<String>()
    private var currentTextSizeSp: Float = 14f

    // Owned by asrExecutor while recording. Mirrors MainActivity's realtime
    // simulated-streaming path so the floating overlay shows partial ASR quickly.
    private val audioBuffer = ArrayList<Float>(SAMPLE_RATE * 5)
    private var vadOffset: Int = 0
    private var speechStarted: Boolean = false
    private var lastDecodeTimeSeconds: Double = 0.0
    private var lastPartialDecodeCostSeconds: Double = 0.0
    private var lastPartialText: String = ""
    private var lastPartialLanguage: AsrLanguage = AsrLanguage.UNKNOWN

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        assetPackManager.registerListener(assetPackListener)

        usbMicDetector = UsbMicDetector(
            context = this,
            requiredDevice = UsbMicDetector.JIELI_UAC_DEMO,
            logTag = "FloatingAsrService",
        )
        usbMicDetector.start({ connected ->
            isUsbMicConnected = connected
            Log.d("FloatingAsrService", "USB mic state changed: connected=$connected")
        }, mainHandler)
        isUsbMicConnected = usbMicDetector.isConnected
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MIC -> {
                targetLanguage = TargetLanguage.fromPosition(
                    intent.getIntExtra(EXTRA_TARGET_LANGUAGE, TargetLanguage.ENGLISH.ordinal)
                )
                startTypedForeground(InputSource.MIC, getString(R.string.floating_running_mic))
                startFloatingSession(InputSource.MIC, intent)
            }
            ACTION_START_SYSTEM_AUDIO -> {
                targetLanguage = TargetLanguage.fromPosition(
                    intent.getIntExtra(EXTRA_TARGET_LANGUAGE, TargetLanguage.ENGLISH.ordinal)
                )
                startTypedForeground(InputSource.SYSTEM_AUDIO, getString(R.string.floating_running_system_audio))
                startFloatingSession(InputSource.SYSTEM_AUDIO, intent)
            }
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun startFloatingSession(source: InputSource, intent: Intent) {
        // showOverlay()
        clearLines()
        updateOverlay(getString(R.string.status_initializing), "")

        asrExecutor.execute {
            try {
                stopAudioInput()
                initModelsIfNeeded()
                val ok = when (source) {
                    InputSource.MIC -> initMicAudioRecord()
                    InputSource.SYSTEM_AUDIO -> initSystemAudioRecord(intent)
                }

                if (!ok) {
                    updateOverlay("Failed to initialize audio input.", "")
                    stopSelf()
                    return@execute
                }

                resetSimulateStreamingState()
                vad.reset()
                audioRecord?.startRecording()
                isRecording = true
                recordingStartTimeMillis = SystemClock.elapsedRealtime()
                updateOverlay(
                    if (source == InputSource.MIC) getString(R.string.floating_running_mic)
                    else getString(R.string.floating_running_system_audio),
                    ""
                )
                recordingThread = thread(start = true, name = "floating-asr-audio") { processSamples() }
            } catch (e: Throwable) {
                updateOverlay("Floating ASR failed: ${e.message ?: e.javaClass.simpleName}", "")
                stopSelf()
            }
        }
    }

    private fun initModelsIfNeeded() {
        if (::recognizer.isInitialized && ::vad.isInitialized) return

        val senseVoiceAssets = resolveSenseVoiceAssets()
        val isAbsolutePath = senseVoiceAssets.model.startsWith("/")
        val recognizerConfig = getSenseVoiceSmallRecognizerConfig(
            sampleRate = SAMPLE_RATE,
            model = senseVoiceAssets.model,
            tokens = senseVoiceAssets.tokens,
        )
        val vadConfig = getSileroVadForSenseVoiceConfig()

        // Update VAD path if it's in asr_assets
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        val pack = assetPackManager.getPackLocation("asr_assets")
        if (pack != null) {
            val vadFile = File(pack.assetsPath(), "silero_vad.onnx")
            if (vadFile.exists()) {
                vadConfig.sileroVadModelConfig.model = vadFile.absolutePath
            }
        }

        try {
            recognizer = if (isAbsolutePath) {
                OfflineRecognizer(config = recognizerConfig)
            } else {
                OfflineRecognizer(assetManager = application.assets, config = recognizerConfig)
            }
            
            val isVadAbsolutePath = vadConfig.sileroVadModelConfig.model.startsWith("/")
            vad = if (isVadAbsolutePath) {
                Vad(config = vadConfig)
            } else {
                Vad(assetManager = application.assets, config = vadConfig)
            }
        } catch (assetError: Throwable) {
            Log.w("FloatingAsrService", "Failed to init models from PAD/assets, retrying from internal", assetError)
            if (::recognizer.isInitialized) try { recognizer.release() } catch (_: Exception) {}
            if (::vad.isInitialized) try { vad.release() } catch (_: Exception) {}

            val modelFile = copyAssetToInternalFile(senseVoiceAssets.model)
            val tokensFile = copyAssetToInternalFile(senseVoiceAssets.tokens)
            val vadFile = copyAssetToInternalFile("silero_vad.onnx")

            recognizer = OfflineRecognizer(
                config = getSenseVoiceSmallRecognizerConfig(
                    sampleRate = SAMPLE_RATE,
                    model = modelFile.absolutePath,
                    tokens = tokensFile.absolutePath,
                ),
            )
            vad = Vad(
                config = getSileroVadForSenseVoiceConfig().apply {
                    sileroVadModelConfig.model = vadFile.absolutePath
                },
            )
        }
    }

    private fun initMicAudioRecord(): Boolean {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }

        // Try the preferred (native) capture rate first, then fall back.
        val rates = intArrayOf(PREFERRED_CAPTURE_SAMPLE_RATE, SAMPLE_RATE)
        for (rate in rates) {
            val minBytes = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBytes <= 0) continue

            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBytes * 2,
                )
            } catch (t: Throwable) {
                Log.w("FloatingAsrService", "AudioRecord(mic) @ ${rate}Hz threw", t)
                null
            }

            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                audioRecord = record
                captureSampleRate = rate
                captureResampler = AudioResampler.forCaptureRate(rate)
                Log.i(
                    "FloatingAsrService",
                    "Mic AudioRecord opened @ ${rate}Hz (resampling to ${SAMPLE_RATE}Hz: ${captureResampler != null})",
                )

                // Force routing to the USB mic when present so Android doesn't fall back to
                // the built-in mic even though a USB audio input is connected.
                val preferred = if (::usbMicDetector.isInitialized) usbMicDetector.getPreferredUsbAudioInput() else null
                if (preferred != null) {
                    val ok = record.setPreferredDevice(preferred)
                    Log.d("FloatingAsrService", "setPreferredDevice(USB) => $ok")
                }
                return true
            } else {
                record?.release()
            }
        }
        return false
    }

    private fun initSystemAudioRecord(intent: Intent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }

        val resultCode = intent.getIntExtra(EXTRA_MEDIA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = getMediaProjectionData(intent) ?: return false
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data) ?: return false

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()

        // Try preferred native capture rate (48 kHz) first, then fall back to 16 kHz.
        val rates = intArrayOf(PREFERRED_CAPTURE_SAMPLE_RATE, SAMPLE_RATE)
        for (rate in rates) {
            val audioFormat = AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBytes = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBytes <= 0) continue

            val record = try {
                AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBytes * 2)
                    .setAudioPlaybackCaptureConfig(playbackConfig)
                    .build()
            } catch (t: Throwable) {
                Log.w("FloatingAsrService", "AudioRecord(playbackCapture) @ ${rate}Hz threw", t)
                null
            }

            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                audioRecord = record
                captureSampleRate = rate
                captureResampler = AudioResampler.forCaptureRate(rate)
                Log.i(
                    "FloatingAsrService",
                    "System-audio AudioRecord opened @ ${rate}Hz (resampling to ${SAMPLE_RATE}Hz: ${captureResampler != null})",
                )
                return true
            } else {
                record?.release()
            }
        }
        return false
    }

    private fun getMediaProjectionData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_DATA)
        }
    }

    private fun processSamples() {
        // Read in chunks whose duration matches one VAD window at the target
        // 16 kHz rate (~32 ms). At 48 kHz capture that's 512 * 3 = 1536 samples.
        val readSize = VAD_WINDOW_SIZE * (captureSampleRate / SAMPLE_RATE).coerceAtLeast(1)
        val buffer = ShortArray(readSize)
        while (isRecording) {
            if (!isUsbMicConnected && SystemClock.elapsedRealtime() - recordingStartTimeMillis > RECORDING_LIMIT_MILLIS) {
                mainHandler.post {
                    updateOverlay(getString(R.string.usb_mic_required_alert_title), getString(R.string.usb_mic_required_alert_message))
                    stopSelf()
                }
                break
            }
            val record = audioRecord ?: break
            val ret = try {
                record.read(buffer, 0, buffer.size)
            } catch (_: IllegalStateException) {
                break
            }
            if (ret > 0) {
                val captured = FloatArray(ret) { buffer[it] / 32768.0f }
                // Resample to 16 kHz for the VAD + recognizer pipeline. If
                // capture already ran at SAMPLE_RATE, this is a no-op passthrough.
                val samples16k = captureResampler?.process(captured) ?: captured
                if (samples16k.isEmpty()) continue
                asrExecutor.execute {
                    if (!isRecording || !::vad.isInitialized) return@execute
                    processSimulateStreaming(samples16k)
                }
            }
        }
    }

    private fun resetSimulateStreamingState() {
        audioBuffer.clear()
        vadOffset = 0
        speechStarted = false
        lastDecodeTimeSeconds = 0.0
        lastPartialDecodeCostSeconds = 0.0
        lastPartialText = ""
        lastPartialLanguage = AsrLanguage.UNKNOWN
        // Drop any streaming FIR history from a previous session so the first
        // ~1 ms of the new session isn't smeared with stale samples.
        captureResampler?.reset()
    }

    private fun processSimulateStreaming(samples: FloatArray) {
        if (!::recognizer.isInitialized || !::vad.isInitialized) return
        samples.forEach { audioBuffer.add(it) }

        while (vadOffset + VAD_WINDOW_SIZE <= audioBuffer.size) {
            val chunk = audioBuffer.toFloatArray(vadOffset, vadOffset + VAD_WINDOW_SIZE)
            vad.acceptWaveform(chunk)
            vadOffset += VAD_WINDOW_SIZE
            if (!speechStarted && vad.isSpeechDetected()) {
                speechStarted = true
                lastDecodeTimeSeconds = nowSeconds()
            }
        }

        if (!speechStarted) trimPreRoll()
        maybeDecodePartial()
        drainFinalVadSegments()
    }

    private fun trimPreRoll() {
        val cap = PRE_ROLL_WINDOWS * VAD_WINDOW_SIZE
        if (audioBuffer.size > cap) {
            val drop = audioBuffer.size - cap
            audioBuffer.subList(0, drop).clear()
            vadOffset = maxOf(0, vadOffset - drop)
        }
    }

    private fun maybeDecodePartial() {
        if (!speechStarted || audioBuffer.isEmpty()) return
        val now = nowSeconds()
        val bufferSeconds = audioBuffer.size.toDouble() / SAMPLE_RATE
        val due = now - lastDecodeTimeSeconds > maxOf(PARTIAL_DECODE_INTERVAL_SECONDS, lastPartialDecodeCostSeconds)

        if (bufferSeconds <= PARTIAL_DECODE_MAX_SECONDS && due) {
            val start = maxOf(0, audioBuffer.size - (PARTIAL_TAIL_SECONDS * SAMPLE_RATE).toInt())
            val tail = audioBuffer.toFloatArray(start, audioBuffer.size)
            val t0 = nowSeconds()
            val result = decodeResult(tail)
            lastPartialDecodeCostSeconds = nowSeconds() - t0
            val rawText = result.text.trim()
            val text = ChineseTextConverter.toTraditional(rawText)
            if (text.isNotBlank() && text != lastPartialText) {
                lastPartialText = text
                lastPartialLanguage = AsrLanguage.fromSenseVoiceTag(result.lang, rawText)
                publishCurrentOverlay()
            }
            lastDecodeTimeSeconds = now
        } else if (bufferSeconds > PARTIAL_DECODE_MAX_SECONDS && lastDecodeTimeSeconds != Double.POSITIVE_INFINITY) {
            lastDecodeTimeSeconds = Double.POSITIVE_INFINITY
        }
    }

    private fun drainFinalVadSegments() {
        while (::vad.isInitialized && !vad.empty()) {
            val segment = vad.front()
            vad.pop()
            val result = decodeResult(segment.samples)
            val rawText = result.text.trim()
            if (rawText.isBlank()) continue

            val text = ChineseTextConverter.toTraditional(rawText)
            val language = AsrLanguage.fromSenseVoiceTag(result.lang, rawText)
            appendFinalSegment(text, language)
        }
    }

    private fun appendFinalSegment(text: String, language: AsrLanguage) {
        appendTranscript(text)
        lastPartialText = ""
        lastPartialLanguage = AsrLanguage.UNKNOWN
        audioBuffer.clear()
        vadOffset = 0
        speechStarted = false
        lastDecodeTimeSeconds = 0.0
        lastPartialDecodeCostSeconds = 0.0
        publishCurrentOverlay()

        LocalTranslationEngine.translate(text, language, targetLanguage) { output ->
            appendTranslation(output.text)
            publishCurrentOverlay()
        }
    }

    private fun flushPendingSpeech() {
        if (!::vad.isInitialized) return
        vad.flush()
        drainFinalVadSegments()
        if (speechStarted && lastPartialText.isNotBlank()) {
            appendFinalSegment(lastPartialText, lastPartialLanguage)
        }
        resetSimulateStreamingState()
    }

    private fun decodeResult(samples: FloatArray): OfflineRecognizerResult {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream)
        } finally {
            stream.release()
        }
    }

    private fun showOverlay() {
        if (overlayView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_floating_asr, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 32
            y = 160
        }

        view.findViewById<Button>(R.id.floating_overlay_close_button).setOnClickListener {
            stopSelf()
        }
        view.findViewById<Button>(R.id.floating_overlay_font_increase).setOnClickListener {
            if (currentTextSizeSp < 32f) {
                currentTextSizeSp += 2f
                updateTextSize()
            }
        }
        view.findViewById<Button>(R.id.floating_overlay_font_decrease).setOnClickListener {
            if (currentTextSizeSp > 8f) {
                currentTextSizeSp -= 2f
                updateTextSize()
            }
        }
        view.findViewById<Button>(R.id.floating_overlay_share_transcript).setOnClickListener {
            shareAsFile("transcription", getTranscriptForSharing())
        }
        view.findViewById<Button>(R.id.floating_overlay_share_summary).setOnClickListener {
            shareAsFile("summary", getTranslationForSharing())
        }
        setupDrag(view, params)

        windowManager.addView(view, params)
        overlayView = view
        overlayParams = params
        updateTextSize()
    }

    private fun updateTextSize() {
        val view = overlayView ?: return
        val transcriptText = view.findViewById<TextView>(R.id.floating_overlay_transcript_text)
        val translationText = view.findViewById<TextView>(R.id.floating_overlay_translation_text)
        transcriptText.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentTextSizeSp)
        translationText.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentTextSizeSp)
    }

    private fun setupDrag(view: View, params: WindowManager.LayoutParams) {
        val header = view.findViewById<View>(R.id.floating_overlay_header)
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        header.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    overlayView?.let { windowManager.updateViewLayout(it, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateOverlay(transcript: String, translation: String) {
        mainHandler.post {
            val view = overlayView ?: return@post
            val transcriptText = view.findViewById<TextView>(R.id.floating_overlay_transcript_text)
            val translationText = view.findViewById<TextView>(R.id.floating_overlay_translation_text)

            transcriptText.text = transcript.ifBlank { getString(R.string.realtime_transcript_hint) }
            translationText.text = translation.ifBlank { getString(R.string.realtime_translation_hint) }

            scrollTextPaneToBottom(view.findViewById(R.id.floating_overlay_transcript_scroll), transcriptText)
            scrollTextPaneToBottom(view.findViewById(R.id.floating_overlay_translation_scroll), translationText)
        }
    }

    private fun scrollTextPaneToBottom(scrollView: ScrollView, textView: TextView) {
        textView.post {
            scrollView.post {
                scrollView.scrollTo(0, textView.bottom)
                scrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun publishCurrentOverlay() {
        val pair = synchronized(linesLock) {
            buildString {
                append(transcriptLines.takeLast(MAX_LINES).joinToString("\n"))
                if (lastPartialText.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append("… ").append(lastPartialText)
                }
            } to translationLines.takeLast(MAX_LINES).joinToString("\n")
        }
        updateOverlay(pair.first, pair.second)
    }

    private fun ArrayList<Float>.toFloatArray(start: Int, end: Int): FloatArray {
        val out = FloatArray(end - start)
        for (i in start until end) out[i - start] = this[i]
        return out
    }

    private fun nowSeconds(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000_000.0

    private fun appendTranscript(text: String) {
        synchronized(linesLock) {
            transcriptLines += text
            while (transcriptLines.size > MAX_LINES) transcriptLines.removeAt(0)
        }
    }

    private fun appendTranslation(text: String) {
        synchronized(linesLock) {
            translationLines += text
            while (translationLines.size > MAX_LINES) translationLines.removeAt(0)
        }
    }

    private fun clearLines() {
        synchronized(linesLock) {
            transcriptLines.clear()
            translationLines.clear()
        }
    }

    private fun stopAudioInput() {
        isRecording = false
        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (_: Throwable) {
            }
            record.release()
        }
        audioRecord = null
        mediaProjection?.stop()
        mediaProjection = null
        // Drop resampler state and forget the capture rate so the next
        // session negotiates it again from scratch.
        captureResampler?.reset()
        captureResampler = null
        captureSampleRate = SAMPLE_RATE
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Floating ASR", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun startTypedForeground(source: InputSource, text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = when (source) {
                InputSource.MIC -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                InputSource.SYSTEM_AUDIO -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && source == InputSource.SYSTEM_AUDIO) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, FloatingAsrService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.floating_overlay_title))
            .setContentText(text)
            .setOngoing(true)
            .addAction(R.mipmap.ic_launcher, getString(R.string.stop), stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        if (::usbMicDetector.isInitialized) usbMicDetector.stop()
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        assetPackManager.unregisterListener(assetPackListener)
        
        stopAudioInput()
        recordingThread?.join(1000)
        recordingThread = null

        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Throwable) {
            }
        }
        overlayView = null
        overlayParams = null

        asrExecutor.execute {
            flushPendingSpeech()
            if (::vad.isInitialized) vad.release()
            if (::recognizer.isInitialized) recognizer.release()
            LocalTranslationEngine.close()
        }
        asrExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun resolveSenseVoiceAssets(): SenseVoiceAssetPaths {
        // Try to load from Play Asset Delivery asr_assets pack first
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        try {
            val pack = assetPackManager.getPackLocation("asr_assets")
            if (pack != null) {
                val assetsPath = pack.assetsPath()
                val modelFile = File(assetsPath, FLAT_SENSE_VOICE_SMALL_MODEL)
                val tokensFile = File(assetsPath, FLAT_SENSE_VOICE_SMALL_TOKENS)
                if (modelFile.exists() && tokensFile.exists()) {
                    Log.i("FloatingAsrService", "Found SenseVoice assets in asr_assets pack: ${modelFile.absolutePath}")
                    return SenseVoiceAssetPaths(modelFile.absolutePath, tokensFile.absolutePath)
                }
            }
        } catch (e: Exception) {
            Log.e("FloatingAsrService", "Failed to check asr_assets pack location", e)
        }

        val candidates = listOf(
            SenseVoiceAssetPaths(FLAT_SENSE_VOICE_SMALL_MODEL, FLAT_SENSE_VOICE_SMALL_TOKENS),
            SenseVoiceAssetPaths(DEFAULT_SENSE_VOICE_SMALL_MODEL, DEFAULT_SENSE_VOICE_SMALL_TOKENS),
        )
        return candidates.firstOrNull { assetExists(it.model) && assetExists(it.tokens) }
            ?: throw IllegalStateException("Missing assets. Expected SenseVoice models in asr_assets or assets folder.")
    }

    private fun shareAsFile(prefix: String, text: String) {
        if (text.isBlank()) return
        
        val dateString = SimpleDateFormat("yyMMdd_HHmm", Locale.getDefault()).format(Date())
        val fileName = "${prefix}_$dateString.txt"
        val file = File(cacheDir, fileName)
        
        try {
            FileOutputStream(file).use { output ->
                output.write(text.toByteArray())
            }
            
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(intent, fileName).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chooser)
        } catch (e: Exception) {
            Log.e("FloatingAsrService", "Failed to share file", e)
            mainHandler.post {
                Toast.makeText(this, "Failed to share file: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun getTranscriptForSharing(): String {
        return synchronized(linesLock) {
            transcriptLines.joinToString("\n") + (if (lastPartialText.isNotBlank()) "\n$lastPartialText" else "")
        }
    }

    private fun getTranslationForSharing(): String {
        return synchronized(linesLock) {
            translationLines.joinToString("\n")
        }
    }

    private fun assetExists(assetPath: String): Boolean = try {
        application.assets.open(assetPath).use { }
        true
    } catch (_: IOException) {
        false
    }

    private fun copyAssetToInternalFile(assetPath: String): File {
        val output = File(filesDir, "sherpa_assets/${assetPath.replace('/', '_')}")
        if (output.isFile && output.length() > 0L) return output
        output.parentFile?.mkdirs()
        application.assets.open(assetPath).use { input ->
            output.outputStream().use { outputStream -> input.copyTo(outputStream) }
        }
        if (!output.isFile || output.length() == 0L) throw IOException("Failed to copy asset: $assetPath")
        return output
    }
}

