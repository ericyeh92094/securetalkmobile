package com.securetalk_android.app

import com.k2fsa.sherpa.onnx.*

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.AssetPackStateUpdateListener
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

private const val TAG = "sherpa-onnx"
private const val REQUEST_RECORD_AUDIO_PERMISSION = 200
private const val REQUEST_PICK_AUDIO = 201
private const val REQUEST_MEDIA_PROJECTION = 202
private const val REQUEST_POST_NOTIFICATIONS = 203

private const val VAD_WINDOW_SIZE = 512
// Number of 512-sample (~32 ms) windows kept in front of the VAD's
// speech-detection point so the utterance onset isn't clipped. Silero VAD
// typically flips 50-150 ms *after* speech actually begins, and SenseVoice --
// being an offline (non-streaming) model -- is sensitive to a clipped onset:
// it can miss the first syllable or pick the wrong language tag. 30 windows
// ≈ 0.96 s of pre-roll leaves comfortable headroom without hurting latency.
private const val PRE_ROLL_WINDOWS = 30
private const val MAX_SENTENCES = 20
private const val RECORDING_LIMIT_MILLIS = 60_000L
private const val PARTIAL_DECODE_INTERVAL_SECONDS = 0.4
private const val PARTIAL_DECODE_MAX_SECONDS = 30.0
// Fallback tail length when we somehow don't have a recorded utterance-start
// index (shouldn't happen in normal flow -- speech has been detected but the
// pre-roll cleanup dropped the marker). Kept only as a safety net; the
// primary partial-decode path now uses [speechStartIndex] so SenseVoice sees
// the same left context it was trained on.
private const val PARTIAL_TAIL_SECONDS = 3.0
private const val QWEN3_SUMMARY_ASSET_DIR = "qwen3"
private const val QWEN3_SUMMARY_EXTERNAL_DIR = "qwen3-summary"
private const val PREFS_NAME = "securetalk_settings"
private const val PREF_REALTIME_ASR_LANGUAGE = "realtime_asr_language"
private val QWEN3_SUMMARY_REQUIRED_FILES = listOf(
    "small.bin",
    "small.bin.tokenizer",
    "small.bin.template",
    "small.bin.template.with-system",
    "small.bin.template.with-thinking",
    "small.bin.template.with-system-and-thinking",
)

class MainActivity : AppCompatActivity() {
    private enum class FeatureMode { DASHBOARD, OFFLINE, REALTIME, BIDI, FLOATING }
    private enum class RecordingMode { REALTIME, BIDI }
    private enum class RealtimeOutputMode { TRANSLATION, SUMMARY }

    private data class SenseVoiceAssetPaths(val model: String, val tokens: String)
    private data class OfflineLine(
        val startSeconds: Double,
        val endSeconds: Double,
        val text: String,
        val language: AsrLanguage,
    )
    private data class BidiEntry(
        val source: String,
        var translation: String,
        val sourceLanguage: AsrLanguage,
    )

    private val permissions: Array<String> = arrayOf(Manifest.permission.RECORD_AUDIO)
    private val asrExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // Qwen3 summary generation is a native call that can take tens of seconds to
    // several minutes on-device. It must NOT share a queue with the short ASR /
    // VAD housekeeping tasks, otherwise a summary in flight will pin the ASR
    // executor thread and any main-thread call that submits+get()s onto it
    // (e.g. startRecording()) will ANR. See MainActivity#startRecording.
    private val summaryExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private lateinit var recognizer: OfflineRecognizer
    private lateinit var vad: Vad
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null

    private lateinit var statusText: TextView
    private lateinit var downloadStatusContainer: View
    private lateinit var downloadStatusText: TextView
    private lateinit var usbErrorMark: ImageView
    private lateinit var usbMicDetector: UsbMicDetector
    private lateinit var mainScrollView: ScrollView
    private lateinit var offlineTabButton: Button
    private lateinit var realtimeTabButton: Button
    private lateinit var bidiTabButton: Button
    private lateinit var floatingTabButton: Button
    private lateinit var offlinePanel: LinearLayout
    private lateinit var realtimePanel: LinearLayout
    private lateinit var bidiPanel: LinearLayout
    private lateinit var floatingPanel: LinearLayout
    private var dashboardContainer: View? = null
    private var dashboardWelcome: View? = null

    private var offlineBackButton: ImageButton? = null
    private var realtimeBackButton: ImageButton? = null
    private var bidiBackButton: ImageButton? = null

    private lateinit var pickAudioButton: Button
    private lateinit var runOfflineButton: Button
    private lateinit var summarizeOfflineButton: Button
    private lateinit var copyOfflineButton: Button
    private lateinit var shareOfflineButton: Button
    private lateinit var shareOfflineSummaryButton: Button
    private lateinit var offlineFileText: TextView
    private lateinit var offlineResultText: TextView
    private lateinit var offlineTranslationText: TextView
    private lateinit var offlineTranscriptScroll: ScrollView
    private lateinit var offlineTranslationScroll: ScrollView

    private lateinit var realtimeRecordButton: Button
    private lateinit var realtimeTranslationTabButton: Button
    private lateinit var realtimeSummaryTabButton: Button
    private lateinit var realtimeTranslationSwitch: CompoundButton
    private lateinit var realtimeTargetSpinner: Spinner
    private lateinit var realtimeSummaryButton: Button
    private lateinit var realtimeTranscriptText: TextView
    private lateinit var realtimeOutputTitle: TextView
    private lateinit var realtimeTranslationText: TextView
    private lateinit var copyRealtimeButton: Button
    private lateinit var shareRealtimeButton: Button
    private lateinit var shareRealtimeSummaryButton: Button
    private lateinit var realtimeTranscriptScroll: ScrollView
    private lateinit var realtimeTranslationScroll: ScrollView

    private lateinit var bidiRecordButton: Button
    private lateinit var bidiLeftText: TextView
    private lateinit var bidiRightText: TextView

    private var bidiLeftTarget = TargetLanguage.ENGLISH
    private var bidiRightTarget = TargetLanguage.CHINESE_TRADITIONAL

    private var realtimeAsrLanguage: AsrRecognitionLanguage = AsrRecognitionLanguage.FOLLOW_UI
    // Cached SenseVoice assets from the last successful init so we can rebuild
    // the recognizer without re-resolving from Play Asset Delivery.
    private var lastSenseVoiceAssets: SenseVoiceAssetPaths? = null
    // Actual SenseVoice `language` tag baked into the current recognizer. Used
    // to decide whether a mode switch or setting change requires a rebuild.
    // `null` means the recognizer has not been initialized yet.
    private var currentRecognizerLanguage: String? = null
    // Tracks which VAD tuning profile is currently loaded. BiDi mode uses a
    // tighter profile so per-utterance language detection is cleaner.
    private var currentVadProfileIsBidi: Boolean? = null

    private lateinit var copyBidiButton: Button
    private lateinit var bidiSettingsButton: ImageButton
    private lateinit var realtimeSettingsButton: ImageButton
    private lateinit var bidiLeftScroll: ScrollView
    private lateinit var bidiRightScroll: ScrollView

    private lateinit var offlineFontIncrease: Button
    private lateinit var offlineFontDecrease: Button
    private lateinit var realtimeFontIncrease: Button
    private lateinit var realtimeFontDecrease: Button
    private lateinit var bidiFontIncrease: Button
    private lateinit var bidiFontDecrease: Button

    private lateinit var floatingStartMicButton: Button
    private lateinit var floatingStartSystemAudioButton: Button
    private lateinit var floatingStopButton: Button
    private lateinit var floatingTargetSpinner: Spinner
    private lateinit var floatingStatusText: TextView

    private lateinit var activityManager: ActivityManager
    private lateinit var activityAdapter: ActivityLogAdapter
    private lateinit var recentActivityList: RecyclerView
    private lateinit var recentActivityHintView: View
    private lateinit var clearActivityButton: ImageButton
    private var currentActivityId: String? = null

    // VOICE_RECOGNITION requests an ASR-tuned capture chain from the platform:
    // flatter frequency response, no aggressive AGC, and no music-oriented
    // AEC/NS post-processing that MIC can apply. Empirically this reduces the
    // difference between the offline (file-in) path and the realtime capture
    // path for SenseVoice.
    private val audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
    // Rate at which the sherpa-onnx recognizer + Silero VAD run internally.
    // All downstream code (VAD windows, timing math, feature extraction) stays
    // at this rate; we resample captured audio to it once at intake.
    private val sampleRateInHz = 16000
    // Preferred AudioRecord capture rate. Most modern Android devices -- and
    // in particular USB UAC microphones like the JIELI demo device -- run
    // natively at 48 kHz. Capturing at the native rate avoids Android's
    // built-in resampler and lets us apply a proper anti-aliased decimator in
    // Kotlin before feeding the 16 kHz pipeline.
    private val preferredCaptureSampleRateHz = 48000
    // Actual capture rate we ended up opening AudioRecord with (either the
    // preferred rate or [sampleRateInHz] as a fallback).
    private var captureSampleRateHz: Int = sampleRateInHz
    // Streaming 48→16 kHz resampler; null when capture already runs at 16 kHz.
    private var captureResampler: AudioResampler? = null
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var currentMode = FeatureMode.DASHBOARD
    private var isUsbMicConnected = false
    private var recordingStartTimeMillis: Long = 0
    private var currentRecordingMode: RecordingMode? = null
    private var pickedAudioUri: Uri? = null
    private var pickedAudioName: String = ""
    private var offlineGeneration: Long = 0
    private var offlineTranscriptForSummary: String = ""
    private var qwen3Summary: Qwen3Summary? = null

    private val realtimeSentences = mutableListOf<String>()
    private val realtimeTranslations = mutableListOf<String>()
    private var realtimePartial: String = ""
    private var realtimeOutputMode = RealtimeOutputMode.TRANSLATION
    private var realtimeSummaryText: String = ""
    private var realtimeGeneration: Long = 0
    private var realtimeSummaryGeneration: Long = 0

    private val bidiLeftEntries = mutableListOf<BidiEntry>()
    private val bidiRightEntries = mutableListOf<BidiEntry>()
    private var bidiLeftTemp: String = ""
    private var bidiRightTemp: String = ""
    private var bidiGeneration: Long = 0
    private var isPanelSwapped = false
    private var currentTextSizeSp: Float = 14f
    private var lastDownloadErrorCode: Int? = null

    private val assetPackListener = AssetPackStateUpdateListener { state ->
        val packs = listOf("qwen3_assets_1", "qwen3_assets_2")
        if (state.name() in packs) {
            updateDownloadStatusUI()
            if (state.status() == AssetPackStatus.COMPLETED) {
                Log.i(TAG, "Asset pack ${state.name()} completed. Refreshing UI.")
            }
        }
    }

    // Owned by asrExecutor while recording.
    private val audioBuffer = ArrayList<Float>(sampleRateInHz * 5)
    private var vadOffset: Int = 0
    private var speechStarted: Boolean = false
    // Index into [audioBuffer] where the currently active utterance is
    // considered to have started. Set when Silero VAD first flips
    // isSpeechDetected() during a segment, and shifted whenever the front of
    // the buffer is trimmed. Used by [maybeDecodePartial] so partial decodes
    // include full left context from the utterance onset rather than the
    // arbitrary last 3 s of the buffer. -1 means "no marker yet".
    private var speechStartIndex: Int = -1
    private var lastDecodeTimeSeconds: Double = 0.0
    private var lastPartialDecodeCostSeconds: Double = 0.0
    private var lastPartialText: String = ""
    private var lastPartialLanguage: AsrLanguage = AsrLanguage.UNKNOWN

    @Volatile private var isRecording: Boolean = false
    @Volatile private var modelsReady: Boolean = false
    @Volatile private var isInitializing: Boolean = false
    @Volatile private var isOfflineProcessing: Boolean = false
    @Volatile private var isSummaryProcessing: Boolean = false
    @Volatile private var isRealtimeSummaryProcessing: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LocalTranslationEngine.reset()
        realtimeAsrLanguage = AsrRecognitionLanguage.fromPersistedName(
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_REALTIME_ASR_LANGUAGE, null)
        )
        setContentView(R.layout.activity_main)
        bindViews()
        setupControls()
        updateTextSize()
        ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION)
        initModelsAsync()

        activityManager = ActivityManager(this)
        activityAdapter = ActivityLogAdapter(emptyList()) { item ->
            showActivityDetailsDialog(item)
        }
        recentActivityList.layoutManager = LinearLayoutManager(this)
        recentActivityList.adapter = activityAdapter
        
        clearActivityButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.clear_activity)
                .setMessage("Are you sure you want to clear all activities?")
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    activityManager.clearAll()
                    refreshActivityList()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        
        refreshActivityList()

        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        assetPackManager.registerListener(assetPackListener)
        updateDownloadStatusUI()

        usbMicDetector = UsbMicDetector(
            context = this,
            requiredDevice = UsbMicDetector.JIELI_UAC_DEMO,
            logTag = TAG,
        )
        usbMicDetector.start({ connected ->
            isUsbMicConnected = connected
            usbErrorMark.visibility = if (connected) View.GONE else View.VISIBLE
            Log.d(TAG, "USB mic state changed: connected=$connected")
        })
        isUsbMicConnected = usbMicDetector.isConnected
        usbErrorMark.visibility = if (isUsbMicConnected) View.GONE else View.VISIBLE
    }

    override fun onDestroy() {
        if (::usbMicDetector.isInitialized) usbMicDetector.stop()
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        assetPackManager.unregisterListener(assetPackListener)

        if (isRecording) stopRecording()
        LocalTranslationEngine.close()
        asrExecutor.execute {
            if (::vad.isInitialized) vad.release()
            if (::recognizer.isInitialized) recognizer.release()
        }
        asrExecutor.shutdown()
        summaryExecutor.execute {
            qwen3Summary?.release()
            qwen3Summary = null
        }
        summaryExecutor.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS) return
        val accepted = requestCode == REQUEST_RECORD_AUDIO_PERMISSION &&
                grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!accepted) {
            Toast.makeText(this, getString(R.string.microphone_permission_required), Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val intent = Intent(this, FloatingAsrService::class.java).apply {
                    action = FloatingAsrService.ACTION_START_SYSTEM_AUDIO
                    putExtra(FloatingAsrService.EXTRA_MEDIA_PROJECTION_RESULT_CODE, resultCode)
                    putExtra(FloatingAsrService.EXTRA_MEDIA_PROJECTION_DATA, data)
                    putExtra(FloatingAsrService.EXTRA_TARGET_LANGUAGE, floatingTargetSpinner.selectedItemPosition)
                }
                ContextCompat.startForegroundService(this, intent)
                floatingStatusText.text = getString(R.string.floating_running_system_audio)
            } else {
                floatingStatusText.text = getString(R.string.system_audio_permission_denied)
            }
            return
        }
        if (requestCode == REQUEST_PICK_AUDIO && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            contentResolver.takePersistableUriPermissionIfPossible(uri, data.flags)
            pickedAudioUri = uri
            pickedAudioName = queryDisplayName(uri) ?: uri.lastPathSegment.orEmpty()
            offlineGeneration++
            offlineFileText.text = if (pickedAudioName.isBlank()) uri.toString() else pickedAudioName
            setTextAndScroll(offlineResultText, getString(R.string.offline_ready_hint))
            setTextAndScroll(offlineTranslationText, getString(R.string.summary_placeholder))
            offlineTranscriptForSummary = ""
            copyOfflineButton.isEnabled = false
            shareOfflineButton.isEnabled = false
            summarizeOfflineButton.isEnabled = false
            runOfflineButton.isEnabled = modelsReady
        }
    }

    private fun bindViews() {
        statusText = findViewById(R.id.status_text)
        downloadStatusContainer = findViewById(R.id.download_status_container)
        downloadStatusText = findViewById(R.id.download_status_text)
        usbErrorMark = findViewById(R.id.usb_error_mark)
        mainScrollView = findViewById(R.id.main_scroll_view)
        offlineTabButton = findViewById(R.id.offline_tab_button)
        realtimeTabButton = findViewById(R.id.realtime_tab_button)
        bidiTabButton = findViewById(R.id.bidi_tab_button)
        floatingTabButton = findViewById(R.id.floating_tab_button)
        offlinePanel = findViewById(R.id.offline_panel)
        realtimePanel = findViewById(R.id.realtime_panel)
        bidiPanel = findViewById(R.id.bidi_panel)
        floatingPanel = findViewById(R.id.floating_panel)
        dashboardContainer = findViewById(R.id.dashboard_container)
        dashboardWelcome = findViewById(R.id.dashboard_welcome)

        offlineBackButton = findViewById(R.id.offline_back_button)
        realtimeBackButton = findViewById(R.id.realtime_back_button)
        bidiBackButton = findViewById(R.id.bidi_back_button)

        pickAudioButton = findViewById(R.id.pick_audio_button)
        runOfflineButton = findViewById(R.id.run_offline_button)
        summarizeOfflineButton = findViewById(R.id.summarize_offline_button)
        copyOfflineButton = findViewById(R.id.copy_offline_button)
        shareOfflineButton = findViewById(R.id.share_offline_button)
        shareOfflineSummaryButton = findViewById(R.id.share_offline_summary_button)
        offlineFileText = findViewById(R.id.offline_file_text)
        offlineResultText = findViewById(R.id.offline_result_text)
        offlineTranslationText = findViewById(R.id.offline_translation_text)
        offlineTranscriptScroll = findViewById(R.id.offline_transcript_scroll)
        offlineTranslationScroll = findViewById(R.id.offline_translation_scroll)

        realtimeRecordButton = findViewById(R.id.realtime_record_button)
        realtimeTranslationTabButton = findViewById(R.id.realtime_translation_tab_button)
        realtimeSummaryTabButton = findViewById(R.id.realtime_summary_tab_button)
        realtimeTranslationSwitch = findViewById(R.id.realtime_translation_switch)
        realtimeTargetSpinner = findViewById(R.id.realtime_target_spinner)
        realtimeSummaryButton = findViewById(R.id.realtime_summary_button)
        realtimeTranscriptText = findViewById(R.id.realtime_transcript_text)
        realtimeOutputTitle = findViewById(R.id.realtime_output_title)
        realtimeTranslationText = findViewById(R.id.realtime_translation_text)
        copyRealtimeButton = findViewById(R.id.copy_realtime_button)
        shareRealtimeButton = findViewById(R.id.share_realtime_button)
        shareRealtimeSummaryButton = findViewById(R.id.share_realtime_summary_button)
        realtimeTranscriptScroll = findViewById(R.id.realtime_transcript_scroll)
        realtimeTranslationScroll = findViewById(R.id.realtime_translation_scroll)

        bidiRecordButton = findViewById(R.id.bidi_record_button)
        bidiLeftText = findViewById(R.id.bidi_left_text)
        bidiRightText = findViewById(R.id.bidi_right_text)
        copyBidiButton = findViewById(R.id.copy_bidi_button)
        bidiSettingsButton = findViewById(R.id.bidi_settings_button)
        realtimeSettingsButton = findViewById(R.id.realtime_settings_button)
        bidiLeftScroll = findViewById(R.id.bidi_left_scroll)
        bidiRightScroll = findViewById(R.id.bidi_right_scroll)

        offlineFontIncrease = findViewById(R.id.offline_font_increase)
        offlineFontDecrease = findViewById(R.id.offline_font_decrease)
        realtimeFontIncrease = findViewById(R.id.realtime_font_increase)
        realtimeFontDecrease = findViewById(R.id.realtime_font_decrease)
        bidiFontIncrease = findViewById(R.id.bidi_font_increase)
        bidiFontDecrease = findViewById(R.id.bidi_font_decrease)

        floatingStartMicButton = findViewById(R.id.floating_start_mic_button)
        floatingStartSystemAudioButton = findViewById(R.id.floating_start_system_audio_button)
        floatingStopButton = findViewById(R.id.floating_stop_button)
        floatingTargetSpinner = findViewById(R.id.floating_target_spinner)
        floatingStatusText = findViewById(R.id.floating_status_text)

        recentActivityList = findViewById(R.id.recent_activity_list)
        recentActivityHintView = findViewById(R.id.recent_activity_hint_view)
        clearActivityButton = findViewById(R.id.clear_activity_button)

        setupTextWindowScrolling()
    }

    private fun setupTextWindowScrolling() {
        listOf(
            offlineTranscriptScroll,
            offlineTranslationScroll,
            realtimeTranscriptScroll,
            realtimeTranslationScroll,
            bidiLeftScroll,
            bidiRightScroll,
        ).forEach { scrollView ->
            scrollView.isVerticalScrollBarEnabled = true
            scrollView.isScrollbarFadingEnabled = false
            scrollView.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> view.parent.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.parent.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
    }

    private fun setTextAndScroll(textView: TextView, text: CharSequence) {
        textView.text = text
        textView.post {
            val scrollView = textView.parent as? ScrollView ?: return@post
            scrollView.post {
                val child = scrollView.getChildAt(0)
                scrollView.scrollTo(0, child?.bottom ?: textView.bottom)
                scrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun setupControls() {
        val adapter = ArrayAdapter(this, R.layout.spinner_item_target_language, TargetLanguage.displayNames())
        adapter.setDropDownViewResource(R.layout.spinner_dropdown_item_target_language)
        realtimeTargetSpinner.adapter = adapter
        floatingTargetSpinner.adapter = adapter
        realtimeTargetSpinner.setSelection(TargetLanguage.ENGLISH.ordinal)
        floatingTargetSpinner.setSelection(TargetLanguage.ENGLISH.ordinal)

        val fontIncrListener = View.OnClickListener {
            if (currentTextSizeSp < 32f) {
                currentTextSizeSp += 2f
                updateTextSize()
            }
        }
        val fontDecrListener = View.OnClickListener {
            if (currentTextSizeSp > 8f) {
                currentTextSizeSp -= 2f
                updateTextSize()
            }
        }
        offlineFontIncrease.setOnClickListener(fontIncrListener)
        offlineFontDecrease.setOnClickListener(fontDecrListener)
        realtimeFontIncrease.setOnClickListener(fontIncrListener)
        realtimeFontDecrease.setOnClickListener(fontDecrListener)
        bidiFontIncrease.setOnClickListener(fontIncrListener)
        bidiFontDecrease.setOnClickListener(fontDecrListener)

        offlineTabButton.setOnClickListener { selectMode(FeatureMode.OFFLINE) }
        realtimeTabButton.setOnClickListener { selectMode(FeatureMode.REALTIME) }
        bidiTabButton.setOnClickListener { selectMode(FeatureMode.BIDI) }
        floatingTabButton.setOnClickListener { selectMode(FeatureMode.FLOATING) }

        pickAudioButton.setOnClickListener { pickAudioFile() }
        runOfflineButton.setOnClickListener { startOfflineTranscription() }
        summarizeOfflineButton.setOnClickListener { startOfflineSummary() }
        copyOfflineButton.setOnClickListener { copyText(getString(R.string.offline_transcript_label), formatOfflineExport()) }
        shareOfflineButton.setOnClickListener { shareAsFile("transcription", formatOfflineExport()) }
        shareOfflineSummaryButton.setOnClickListener { shareAsFile("summary", offlineTranslationText.text.toString()) }

        realtimeRecordButton.setOnClickListener {
            if (isRecording && currentRecordingMode == RecordingMode.REALTIME) stopRecording()
            else startRecording(RecordingMode.REALTIME)
        }
        realtimeTranslationTabButton.setOnClickListener { selectRealtimeOutputMode(RealtimeOutputMode.TRANSLATION) }
        realtimeSummaryTabButton.setOnClickListener { selectRealtimeOutputMode(RealtimeOutputMode.SUMMARY) }
        realtimeTranslationSwitch.setOnCheckedChangeListener { _, _ -> refreshRealtimeViews() }
        realtimeSummaryButton.setOnClickListener { startRealtimeSummary() }
        copyRealtimeButton.setOnClickListener {
            copyText(getString(R.string.realtime_transcript_label), realtimeTranscriptText.text.toString() + "\n\n" + realtimeTranslationText.text)
        }
        shareRealtimeButton.setOnClickListener {
            shareAsFile("transcription", realtimeTranscriptText.text.toString() + "\n\n" + realtimeTranslationText.text)
        }
        shareRealtimeSummaryButton.setOnClickListener {
            shareAsFile("summary", realtimeTranslationText.text.toString())
        }

        bidiRecordButton.setOnClickListener {
            if (isRecording && currentRecordingMode == RecordingMode.BIDI) stopRecording()
            else startRecording(RecordingMode.BIDI)
        }
        bidiSettingsButton.setOnClickListener { showBidiSettingsDialog() }
        realtimeSettingsButton.setOnClickListener { showRealtimeSettingsDialog() }
        copyBidiButton.setOnClickListener { copyText(getString(R.string.bidi_conversation_label), formatBidiExport()) }

        floatingStartMicButton.setOnClickListener { startFloatingMicMode() }
        floatingStartSystemAudioButton.setOnClickListener { startFloatingSystemAudioMode() }
        floatingStopButton.setOnClickListener {
            stopService(Intent(this, FloatingAsrService::class.java))
            floatingStatusText.text = getString(R.string.floating_stopped)
        }

        offlineBackButton?.setOnClickListener { selectMode(FeatureMode.DASHBOARD) }
        realtimeBackButton?.setOnClickListener { selectMode(FeatureMode.DASHBOARD) }
        bidiBackButton?.setOnClickListener { selectMode(FeatureMode.DASHBOARD) }

        runOfflineButton.isEnabled = false
        summarizeOfflineButton.isEnabled = false
        realtimeRecordButton.isEnabled = false
        realtimeSummaryButton.isEnabled = false
        bidiRecordButton.isEnabled = false
        copyOfflineButton.isEnabled = false
        shareOfflineButton.isEnabled = false
        shareOfflineSummaryButton.isEnabled = false
        copyRealtimeButton.isEnabled = false
        shareRealtimeButton.isEnabled = false
        shareRealtimeSummaryButton.isEnabled = false
        copyBidiButton.isEnabled = false
        selectMode(FeatureMode.DASHBOARD, scroll = false)
    }

    private fun updateTextSize() {
        val views = listOf(
            offlineResultText,
            offlineTranslationText,
            realtimeTranscriptText,
            realtimeTranslationText,
            bidiLeftText,
            bidiRightText
        )
        views.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentTextSizeSp) }
    }

    private fun initModelsAsync() {
        if (isInitializing || modelsReady) return
        isInitializing = true
        statusText.text = getString(R.string.status_initializing)
        asrExecutor.execute {
            try {
                // Automatically trigger Qwen3 asset download if needed
                triggerQwen3AssetDownload()
                triggerAsrAssetDownload()

                val senseVoiceAssets = resolveSenseVoiceAssets()
                assertSileroVadAssetExists()
                initRecognizers(senseVoiceAssets)
                modelsReady = true
                runOnUiThread {
                    if (statusText.text == getString(R.string.status_initializing)) {
                        statusText.text = getString(R.string.status_ready)
                    }
                    realtimeRecordButton.isEnabled = true
                    bidiRecordButton.isEnabled = true
                    runOfflineButton.isEnabled = pickedAudioUri != null
                    Log.i(TAG, "Models initialized successfully and ready.")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize models", e)
                runOnUiThread {
                    statusText.text = getString(R.string.status_model_error, e.toString())
                }
            } finally {
                isInitializing = false
            }
        }
    }

    private fun initRecognizers(senseVoiceAssets: SenseVoiceAssetPaths) {
        Log.d(TAG, "Initializing recognizer with assets: $senseVoiceAssets")
        lastSenseVoiceAssets = senseVoiceAssets
        val isAbsolutePath = senseVoiceAssets.model.startsWith("/")
        val asrLang = desiredRecognizerLanguageForMode(currentMode)
        val useBidiVad = currentMode == FeatureMode.BIDI
        Log.i(TAG, "SenseVoice language tag: '$asrLang' (mode=$currentMode setting=$realtimeAsrLanguage bidiVad=$useBidiVad)")
        currentRecognizerLanguage = asrLang
        currentVadProfileIsBidi = useBidiVad
        val recognizerConfig = getSenseVoiceSmallRecognizerConfig(
            sampleRate = sampleRateInHz,
            model = senseVoiceAssets.model,
            tokens = senseVoiceAssets.tokens,
            language = asrLang,
        )
        val vadConfig = if (useBidiVad) getSileroVadForSenseVoiceBidiConfig()
        else getSileroVadForSenseVoiceConfig()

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
            Log.d(TAG, "Creating OfflineRecognizer...")
            recognizer = if (isAbsolutePath) {
                OfflineRecognizer(config = recognizerConfig)
            } else {
                OfflineRecognizer(assetManager = application.assets, config = recognizerConfig)
            }
            Log.d(TAG, "OfflineRecognizer created successfully")
            
            Log.d(TAG, "Creating Vad...")
            val isVadAbsolutePath = vadConfig.sileroVadModelConfig.model.startsWith("/")
            vad = if (isVadAbsolutePath) {
                Vad(config = vadConfig)
            } else {
                Vad(assetManager = application.assets, config = vadConfig)
            }
            Log.d(TAG, "Vad created successfully")
        } catch (assetError: Throwable) {
            Log.w(TAG, "Asset-based model initialization failed; retrying from internal files", assetError)
            if (::recognizer.isInitialized) try { recognizer.release() } catch (_: Exception) {}
            if (::vad.isInitialized) try { vad.release() } catch (_: Exception) {}

            Log.d(TAG, "Copying assets to internal files for retry...")
            val modelFile = copyAssetToInternalFile(senseVoiceAssets.model)
            val tokensFile = copyAssetToInternalFile(senseVoiceAssets.tokens)
            val vadFile = copyAssetToInternalFile("silero_vad.onnx")
            
            Log.d(TAG, "Creating OfflineRecognizer from internal files...")
            recognizer = OfflineRecognizer(
                config = getSenseVoiceSmallRecognizerConfig(
                    sampleRate = sampleRateInHz,
                    model = modelFile.absolutePath,
                    tokens = tokensFile.absolutePath,
                    language = asrLang,
                ),
            )
            Log.d(TAG, "OfflineRecognizer created successfully (internal)")
            
            Log.d(TAG, "Creating Vad from internal files...")
            val fallbackVadConfig = if (useBidiVad) getSileroVadForSenseVoiceBidiConfig()
            else getSileroVadForSenseVoiceConfig()
            vad = Vad(
                config = fallbackVadConfig.apply {
                    sileroVadModelConfig.model = vadFile.absolutePath
                },
            )
            Log.d(TAG, "Vad created successfully (internal)")
        }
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
                    Log.i(TAG, "Found SenseVoice assets in asr_assets pack: ${modelFile.absolutePath}")
                    return SenseVoiceAssetPaths(modelFile.absolutePath, tokensFile.absolutePath)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check asr_assets pack location", e)
        }

        val candidates = listOf(
            SenseVoiceAssetPaths(FLAT_SENSE_VOICE_SMALL_MODEL, FLAT_SENSE_VOICE_SMALL_TOKENS),
            SenseVoiceAssetPaths(DEFAULT_SENSE_VOICE_SMALL_MODEL, DEFAULT_SENSE_VOICE_SMALL_TOKENS),
        )
        candidates.forEach { 
             Log.d(TAG, "Candidate: ${it.model}, exists: ${assetExists(it.model)}")
        }
        return candidates.firstOrNull { assetExists(it.model) && assetExists(it.tokens) }
            ?: throw IllegalStateException(
                "Missing assets. Expected either $FLAT_SENSE_VOICE_SMALL_MODEL + $FLAT_SENSE_VOICE_SMALL_TOKENS " +
                        "or $DEFAULT_SENSE_VOICE_SMALL_MODEL + $DEFAULT_SENSE_VOICE_SMALL_TOKENS"
            )
    }

    private fun assertSileroVadAssetExists() {
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        val pack = assetPackManager.getPackLocation("asr_assets")
        if (pack != null && File(pack.assetsPath(), "silero_vad.onnx").exists()) return
        
        if (!assetExists("silero_vad.onnx")) throw IllegalStateException("Missing VAD asset: silero_vad.onnx")
    }

    private fun assetExists(assetPath: String): Boolean = try {
        Log.d(TAG, "Checking if asset exists: $assetPath")
        application.assets.open(assetPath).use { }
        Log.d(TAG, "Asset exists: $assetPath")
        true
    } catch (e: IOException) {
        Log.d(TAG, "Asset does NOT exist: $assetPath, error: ${e.message}")
        false
    }

    private fun selectMode(mode: FeatureMode, scroll: Boolean = true) {
        if (isRecording) stopRecording()
        currentMode = mode
        offlinePanel.visibility = if (mode == FeatureMode.OFFLINE) View.VISIBLE else View.GONE
        realtimePanel.visibility = if (mode == FeatureMode.REALTIME) View.VISIBLE else View.GONE
        bidiPanel.visibility = if (mode == FeatureMode.BIDI) View.VISIBLE else View.GONE
        floatingPanel.visibility = if (mode == FeatureMode.FLOATING) View.VISIBLE else View.GONE
        dashboardContainer?.visibility = if (mode == FeatureMode.DASHBOARD) View.VISIBLE else View.GONE
        dashboardWelcome?.visibility = if (mode == FeatureMode.DASHBOARD) View.VISIBLE else View.GONE

        offlineTabButton.isSelected = mode == FeatureMode.OFFLINE
        realtimeTabButton.isSelected = mode == FeatureMode.REALTIME
        bidiTabButton.isSelected = mode == FeatureMode.BIDI
        floatingTabButton.isSelected = mode == FeatureMode.FLOATING

        statusText.text = when (mode) {
            FeatureMode.DASHBOARD -> getString(R.string.status_ready)
            FeatureMode.OFFLINE -> getString(R.string.status_offline_mode)
            FeatureMode.REALTIME -> getString(R.string.status_realtime_mode)
            FeatureMode.BIDI -> getString(R.string.status_bidi_mode)
            FeatureMode.FLOATING -> getString(R.string.status_floating_mode)
        }

        // The user-selected ASR language only applies to Realtime / Offline
        // ASR. Rebuild the recognizer if switching in or out of BiDi changes
        // the required SenseVoice `language` tag.
        ensureRecognizerLanguageForMode(mode)

        if (!scroll) return

        val activePanel = when (mode) {
            FeatureMode.DASHBOARD -> null
            FeatureMode.OFFLINE -> offlinePanel
            FeatureMode.REALTIME -> realtimePanel
            FeatureMode.BIDI -> bidiPanel
            FeatureMode.FLOATING -> floatingPanel
        }

        mainScrollView.post {
            if (activePanel != null) {
                mainScrollView.smoothScrollTo(0, maxOf(0, activePanel.top - 24))
            } else {
                mainScrollView.smoothScrollTo(0, 0)
            }
        }
    }

    private fun pickAudioFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "audio/*",
                    "video/mp4",
                    "video/quicktime",
                    "audio/mp4",
                    "audio/m4a",
                    "audio/x-m4a",
                    "audio/wav",
                    "audio/x-wav",
                    "audio/wave",
                ),
            )
        }
        startActivityForResult(intent, REQUEST_PICK_AUDIO)
    }

    private fun startFloatingMicMode() {
        if (!ensureOverlayPermission()) return
        requestNotificationPermissionIfNeeded()
        if (!ensureRecordAudioPermission()) return

        val intent = Intent(this, FloatingAsrService::class.java).apply {
            action = FloatingAsrService.ACTION_START_MIC
            putExtra(FloatingAsrService.EXTRA_TARGET_LANGUAGE, floatingTargetSpinner.selectedItemPosition)
        }
        ContextCompat.startForegroundService(this, intent)
        floatingStatusText.text = getString(R.string.floating_running_mic)
    }

    private fun startFloatingSystemAudioMode() {
        if (!ensureOverlayPermission()) return
        requestNotificationPermissionIfNeeded()
        if (!ensureRecordAudioPermission()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            floatingStatusText.text = getString(R.string.system_audio_requires_android_10)
            Toast.makeText(this, getString(R.string.system_audio_requires_android_10), Toast.LENGTH_LONG).show()
            return
        }

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION)
    }

    private fun ensureOverlayPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) return true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
        floatingStatusText.text = getString(R.string.overlay_permission_required)
        Toast.makeText(this, getString(R.string.overlay_permission_required), Toast.LENGTH_LONG).show()
        return false
    }

    private fun ensureRecordAudioPermission(): Boolean {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION)
        return false
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_POST_NOTIFICATIONS,
        )
        Toast.makeText(this, getString(R.string.notification_permission_hint), Toast.LENGTH_LONG).show()
    }

    private fun startOfflineTranscription() {
        val uri = pickedAudioUri ?: return
        if (!modelsReady || isOfflineProcessing) return
        isOfflineProcessing = true
        runOfflineButton.isEnabled = false
        summarizeOfflineButton.isEnabled = false
        copyOfflineButton.isEnabled = false
        shareOfflineButton.isEnabled = false
        offlineGeneration++
        val generation = offlineGeneration
        offlineTranscriptForSummary = ""
        setTextAndScroll(offlineResultText, getString(R.string.offline_processing))
        setTextAndScroll(offlineTranslationText, getString(R.string.summary_waiting_for_transcript))
        statusText.text = getString(R.string.offline_processing)

        asrExecutor.execute {
            try {
                val audio = loadAudioForOfflineAsr(uri)
                var samples16k = WavReader.resampleTo16k(audio)
                if (!isUsbMicConnected && samples16k.size > sampleRateInHz * 60) {
                    samples16k = samples16k.copyOfRange(0, sampleRateInHz * 60)
                    runOnUiThread { showUsbMicRequiredAlert() }
                }
                val lines = transcribeWithVad(samples16k) { partialLines ->
                    val partialText = formatOfflineLines(partialLines)
                    runOnUiThread {
                        if (generation != offlineGeneration) return@runOnUiThread
                        setTextAndScroll(offlineResultText, partialText)
                    }
                }
                val text = formatOfflineLines(lines)
                val summaryTranscript = formatSummaryTranscript(lines)
                runOnUiThread {
                    if (generation != offlineGeneration) return@runOnUiThread
                    offlineTranscriptForSummary = summaryTranscript
                    setTextAndScroll(offlineResultText, text.ifBlank { getString(R.string.empty_transcript) })
                    setTextAndScroll(offlineTranslationText, if (lines.isEmpty()) getString(R.string.summary_empty) else getString(R.string.summary_ready_hint))
                    copyOfflineButton.isEnabled = text.isNotBlank()
                    shareOfflineButton.isEnabled = text.isNotBlank()
                    shareOfflineSummaryButton.isEnabled = false // Wait for actual summary
                    summarizeOfflineButton.isEnabled = summaryTranscript.isNotBlank()
                    statusText.text = getString(R.string.status_offline_done, lines.size)

                    saveActivity(
                        type = ActivityType.OFFLINE_TRANSCRIPTION,
                        title = pickedAudioName,
                        transcript = text
                    )
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Offline transcription failed", e)
                runOnUiThread {
                    if (generation != offlineGeneration) return@runOnUiThread
                    setTextAndScroll(offlineResultText, getString(R.string.offline_error, e.message ?: e.javaClass.simpleName))
                    setTextAndScroll(offlineTranslationText, getString(R.string.summary_error, e.message ?: e.javaClass.simpleName))
                    statusText.text = getString(R.string.status_offline_mode)
                }
            } finally {
                isOfflineProcessing = false
                runOnUiThread { runOfflineButton.isEnabled = modelsReady && pickedAudioUri != null }
            }
        }
    }

    private fun loadAudioForOfflineAsr(uri: Uri): PcmAudio {
        val lowerName = pickedAudioName.lowercase(Locale.US)
        val lowerType = contentResolver.getType(uri)?.lowercase(Locale.US).orEmpty()
        val isLikelyWav = lowerName.endsWith(".wav") ||
                lowerType == "audio/wav" ||
                lowerType == "audio/x-wav" ||
                lowerType == "audio/wave"

        if (isLikelyWav) {
            return contentResolver.openInputStream(uri)?.use { WavReader.read(it) }
                ?: throw IllegalArgumentException(getString(R.string.selected_audio_open_error))
        }

        return AndroidAudioDecoder.decodeToPcmAudio(this, uri)
    }

    private fun startOfflineSummary() {
        val transcript = offlineTranscriptForSummary.trim()
        if (transcript.isBlank() || isSummaryProcessing) return

        isSummaryProcessing = true
        summarizeOfflineButton.isEnabled = false
        val generation = offlineGeneration
        setTextAndScroll(offlineTranslationText, getString(R.string.summary_processing))
        statusText.text = getString(R.string.summary_processing)

        summaryExecutor.execute {
            try {
                val summaryConfig = prepareQwen3SummaryConfig()
                val summary = qwen3Summary ?: Qwen3Summary(
                    summaryConfig
                ).also { qwen3Summary = it }
                val generatedText = StringBuilder()
                var lastPrefillPercent = -1
                val result = summary.generate(
                    Qwen3SummaryRequest(text = limitTranscriptForQwen3Summary(transcript)),
                    object : Qwen3SummaryProgressCallback {
                        override fun onProgress(phase: Int, current: Int, total: Int, piece: String?): Boolean {
                            if (generation != offlineGeneration) return true

                            when (phase) {
                                QWEN3_SUMMARY_PHASE_PREFILL -> {
                                    val percent = if (total > 0) {
                                        ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                    } else {
                                        0
                                    }
                                    if (percent != lastPrefillPercent) {
                                        lastPrefillPercent = percent
                                        runOnUiThread {
                                            if (generation != offlineGeneration) return@runOnUiThread
                                            setTextAndScroll(offlineTranslationText, getString(R.string.summary_prefill_progress, percent))
                                            statusText.text = getString(R.string.summary_prefill_progress, percent)
                                        }
                                    }
                                }
                                QWEN3_SUMMARY_PHASE_GENERATE -> {
                                    if (!piece.isNullOrEmpty()) {
                                        generatedText.append(piece)
                                        val snapshot = generatedText.toString()
                                        runOnUiThread {
                                            if (generation != offlineGeneration) return@runOnUiThread
                                            setTextAndScroll(offlineTranslationText, snapshot)
                                            statusText.text = getString(R.string.summary_generating_tokens)
                                        }
                                    }
                                }
                            }
                            return false
                        }
                    },
                )
                if (result.errorCode != 0 || result.finishReason == QWEN3_SUMMARY_FINISH_ERROR) {
                    throw IllegalStateException(result.errorMessage.ifBlank { "Qwen3 summary failed: ${result.errorCode}" })
                }
                runOnUiThread {
                    if (generation != offlineGeneration) return@runOnUiThread
                    val finalText = result.text.ifBlank { generatedText.toString() }
                    setTextAndScroll(offlineTranslationText, finalText.ifBlank { getString(R.string.summary_empty) })
                    shareOfflineSummaryButton.isEnabled = finalText.isNotBlank()
                    statusText.text = getString(R.string.summary_done)

                    currentActivityId?.let { id ->
                        addFileToActivity(id, ActivityGeneratedFileKind.SUMMARY, finalText)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Qwen3 summary failed", e)
                runOnUiThread {
                    if (generation != offlineGeneration) return@runOnUiThread
                    setTextAndScroll(offlineTranslationText, getString(R.string.summary_error, e.message ?: e.javaClass.simpleName))
                    statusText.text = getString(R.string.status_offline_mode)
                }
            } finally {
                isSummaryProcessing = false
                runOnUiThread { summarizeOfflineButton.isEnabled = offlineTranscriptForSummary.isNotBlank() }
            }
        }
    }

    private fun startRealtimeSummary() {
        val transcript = currentRealtimeTranscriptForSummary().trim()
        if (transcript.isBlank() || isRealtimeSummaryProcessing) {
            if (transcript.isBlank()) setTextAndScroll(realtimeTranslationText, getString(R.string.realtime_summary_no_transcript))
            return
        }

        isRealtimeSummaryProcessing = true
        realtimeSummaryButton.isEnabled = false
        realtimeSummaryGeneration++
        val generation = realtimeSummaryGeneration
        realtimeSummaryText = getString(R.string.summary_processing)
        selectRealtimeOutputMode(RealtimeOutputMode.SUMMARY)
        setTextAndScroll(realtimeTranslationText, realtimeSummaryText)
        statusText.text = getString(R.string.summary_processing)

        summaryExecutor.execute {
            try {
                val summaryConfig = prepareQwen3SummaryConfig()
                val summary = qwen3Summary ?: Qwen3Summary(
                    summaryConfig
                ).also { qwen3Summary = it }
                val generatedText = StringBuilder()
                var lastPrefillPercent = -1
                val result = summary.generate(
                    Qwen3SummaryRequest(text = limitTranscriptForQwen3Summary(transcript)),
                    object : Qwen3SummaryProgressCallback {
                        override fun onProgress(phase: Int, current: Int, total: Int, piece: String?): Boolean {
                            if (generation != realtimeSummaryGeneration) return true

                            when (phase) {
                                QWEN3_SUMMARY_PHASE_PREFILL -> {
                                    val percent = if (total > 0) {
                                        ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                    } else {
                                        0
                                    }
                                    if (percent != lastPrefillPercent) {
                                        lastPrefillPercent = percent
                                        val text = getString(R.string.summary_prefill_progress, percent)
                                        realtimeSummaryText = text
                                        runOnUiThread {
                                            if (generation != realtimeSummaryGeneration) return@runOnUiThread
                                            if (realtimeOutputMode == RealtimeOutputMode.SUMMARY) setTextAndScroll(realtimeTranslationText, text)
                                            statusText.text = text
                                        }
                                    }
                                }
                                QWEN3_SUMMARY_PHASE_GENERATE -> {
                                    if (!piece.isNullOrEmpty()) {
                                        generatedText.append(piece)
                                        val snapshot = generatedText.toString()
                                        realtimeSummaryText = snapshot
                                        runOnUiThread {
                                            if (generation != realtimeSummaryGeneration) return@runOnUiThread
                                            if (realtimeOutputMode == RealtimeOutputMode.SUMMARY) setTextAndScroll(realtimeTranslationText, snapshot)
                                            statusText.text = getString(R.string.summary_generating_tokens)
                                        }
                                    }
                                }
                            }
                            return false
                        }
                    },
                )
                if (result.errorCode != 0 || result.finishReason == QWEN3_SUMMARY_FINISH_ERROR) {
                    throw IllegalStateException(result.errorMessage.ifBlank { "Qwen3 summary failed: ${result.errorCode}" })
                }
                runOnUiThread {
                    if (generation != realtimeSummaryGeneration) return@runOnUiThread
                    realtimeSummaryText = result.text.ifBlank { generatedText.toString() }.ifBlank { getString(R.string.summary_empty) }
                    if (realtimeOutputMode == RealtimeOutputMode.SUMMARY) setTextAndScroll(realtimeTranslationText, realtimeSummaryText)
                    statusText.text = getString(R.string.summary_done)

                    currentActivityId?.let { id ->
                        addFileToActivity(id, ActivityGeneratedFileKind.SUMMARY, realtimeSummaryText)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Realtime Qwen3 summary failed", e)
                runOnUiThread {
                    if (generation != realtimeSummaryGeneration) return@runOnUiThread
                    realtimeSummaryText = getString(R.string.summary_error, e.message ?: e.javaClass.simpleName)
                    if (realtimeOutputMode == RealtimeOutputMode.SUMMARY) setTextAndScroll(realtimeTranslationText, realtimeSummaryText)
                    statusText.text = getString(R.string.status_realtime_mode)
                }
            } finally {
                isRealtimeSummaryProcessing = false
                runOnUiThread { refreshRealtimeViews() }
            }
        }
    }

    private fun prepareQwen3SummaryConfig(): Qwen3SummaryConfig {
        findExternalQwen3SummaryDir()?.let { dir ->
            return Qwen3SummaryConfig(
                modelPath = File(dir, "small.bin").absolutePath,
                tokenizerPath = File(dir, "small.bin.tokenizer").absolutePath,
                templateBasePath = File(dir, "small.bin.template").absolutePath
            )
        }

        // Try to load from Play Asset Delivery packs
        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        try {
            val pack1 = assetPackManager.getPackLocation("qwen3_assets_1")
            val pack2 = assetPackManager.getPackLocation("qwen3_assets_2")

            if (pack1 != null && pack2 != null) {
                val joinedFile = File(filesDir, "$QWEN3_SUMMARY_EXTERNAL_DIR/small.bin")
                if (!joinedFile.exists() || joinedFile.length() < 1800000000L) {
                    val part1 = File(pack1.assetsPath(), "$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_aa")
                    val part2 = File(pack2.assetsPath(), "$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_ab")
                    if (part1.exists() && part2.exists()) {
                        joinFiles(listOf(part1, part2), joinedFile)
                    }
                }
                
                // Copy or link remaining files from pack1
                QWEN3_SUMMARY_REQUIRED_FILES.filter { it != "small.bin" }.forEach { name ->
                    val assetFile = File(pack1.assetsPath(), "$QWEN3_SUMMARY_ASSET_DIR/$name")
                    val internalFile = File(filesDir, "$QWEN3_SUMMARY_EXTERNAL_DIR/$name")
                    if (assetFile.exists() && (!internalFile.exists() || internalFile.length() == 0L)) {
                        assetFile.copyTo(internalFile, overwrite = true)
                    }
                }

                if (joinedFile.exists() && joinedFile.length() > 1800000000L) {
                    val dir = File(filesDir, QWEN3_SUMMARY_EXTERNAL_DIR)
                    return Qwen3SummaryConfig(
                        modelPath = joinedFile.absolutePath,
                        tokenizerPath = File(dir, "small.bin.tokenizer").absolutePath,
                        templateBasePath = File(dir, "small.bin.template").absolutePath
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load from Play Asset Delivery", e)
        }

        if (QWEN3_SUMMARY_REQUIRED_FILES.all { assetExists("$QWEN3_SUMMARY_ASSET_DIR/$it") }) {
            QWEN3_SUMMARY_REQUIRED_FILES.forEach { copyQwen3SummaryAssetToInternalFile(it) }
            val dir = File(filesDir, QWEN3_SUMMARY_EXTERNAL_DIR)
            return Qwen3SummaryConfig(
                modelPath = File(dir, "small.bin").absolutePath,
                tokenizerPath = File(dir, "small.bin.tokenizer").absolutePath,
                templateBasePath = File(dir, "small.bin.template").absolutePath
            )
        }

        // Install-time asset pack layout: two split parts + tokenizer + templates
        // shipped inside `application.assets` under `assets/qwen3/`. This is the
        // path that runs after the `install-time` delivery type change to
        // qwen3_assets_1 / qwen3_assets_2.
        if (isQwen3SplitAssetLayoutAvailable()) {
            val dir = File(filesDir, QWEN3_SUMMARY_EXTERNAL_DIR)
            dir.mkdirs()
            val joinedFile = File(dir, "small.bin")
            if (!joinedFile.exists() || joinedFile.length() < 1_800_000_000L) {
                Log.i(TAG, "Joining Qwen3 model parts from application.assets into ${joinedFile.absolutePath}")
                joinAssetFiles(
                    listOf(
                        "$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_aa",
                        "$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_ab",
                    ),
                    joinedFile,
                )
            }
            QWEN3_SUMMARY_REQUIRED_FILES.filter { it != "small.bin" }.forEach { name ->
                val out = File(dir, name)
                if (!out.isFile || out.length() == 0L) {
                    copyQwen3SummaryAssetToInternalFile(name)
                }
            }
            if (joinedFile.exists() && joinedFile.length() > 1_800_000_000L) {
                return Qwen3SummaryConfig(
                    modelPath = joinedFile.absolutePath,
                    tokenizerPath = File(dir, "small.bin.tokenizer").absolutePath,
                    templateBasePath = File(dir, "small.bin.template").absolutePath,
                )
            } else {
                Log.e(TAG, "Failed to join Qwen3 model parts; joined size=${joinedFile.length()}")
            }
        }

        val externalDir = getExternalFilesDir(QWEN3_SUMMARY_EXTERNAL_DIR)
        val fallbackPath = externalDir?.absolutePath ?: "Android/data/$packageName/files/$QWEN3_SUMMARY_EXTERNAL_DIR"

        // Check Play Asset Delivery status for better error messages
        try {
            val states = assetPackManager.getPackStates(listOf("qwen3_assets_1", "qwen3_assets_2"))
            val packStates = com.google.android.gms.tasks.Tasks.await(states)
            val p1 = packStates.packStates()["qwen3_assets_1"]
            val p2 = packStates.packStates()["qwen3_assets_2"]
            
            if (p1 != null && p2 != null) {
                val s1 = p1.status()
                val s2 = p2.status()

                if (s1 == AssetPackStatus.FAILED || s2 == AssetPackStatus.FAILED) {
                    val code = if (s1 == AssetPackStatus.FAILED) p1.errorCode() else p2.errorCode()
                    if (isSideloadOrUnavailableErrorCode(code)) {
                        throw IOException(getString(R.string.summary_model_sideload_error, fallbackPath))
                    }
                    throw IOException(getString(R.string.dashboard_download_failed, code))
                }

                val downloadingStatuses = listOf(
                    AssetPackStatus.DOWNLOADING,
                    AssetPackStatus.TRANSFERRING,
                    AssetPackStatus.PENDING
                )
                if (s1 in downloadingStatuses || s2 in downloadingStatuses) {
                    val progress1 = if (p1.totalBytesToDownload() > 0) (p1.bytesDownloaded() * 100 / p1.totalBytesToDownload()).toInt() else 0
                    val progress2 = if (p2.totalBytesToDownload() > 0) (p2.bytesDownloaded() * 100 / p2.totalBytesToDownload()).toInt() else 0
                    val avgProgress = (progress1 + progress2) / 2
                    throw IOException(getString(R.string.summary_model_downloading, avgProgress))
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check asset pack states", e)
        }

        // Ensure the directory exists to help the user
        externalDir?.mkdirs()
        File(filesDir, QWEN3_SUMMARY_EXTERNAL_DIR).mkdirs()

        throw IOException(getString(R.string.summary_model_missing, fallbackPath))
    }

    private fun joinFiles(parts: List<File>, target: File) {
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { output ->
            parts.forEach { part ->
                FileInputStream(part).use { input ->
                    input.copyTo(output)
                }
            }
        }
    }

    /**
     * Streams a list of `application.assets` entries into a single output file
     * on disk. Used to reassemble the two split `small.bin.part_*` files that
     * ship inside the install-time asset packs.
     */
    private fun joinAssetFiles(assetPaths: List<String>, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { output ->
            assetPaths.forEach { path ->
                application.assets.open(path).use { input ->
                    input.copyTo(output)
                }
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            throw IOException("Failed to rename joined Qwen3 model file into place: ${target.absolutePath}")
        }
    }

    private fun findExternalQwen3SummaryDir(): File? {
        val candidates = listOfNotNull(
            getExternalFilesDir(QWEN3_SUMMARY_EXTERNAL_DIR),
            getExternalFilesDir(null)?.let { File(it, QWEN3_SUMMARY_EXTERNAL_DIR) },
            File(filesDir, QWEN3_SUMMARY_EXTERNAL_DIR)
        ).distinctBy { it.absolutePath }

        return candidates.firstOrNull { dir ->
            QWEN3_SUMMARY_REQUIRED_FILES.all { name -> File(dir, name).isFile && File(dir, name).length() > 0L }
        }
    }

    private fun copyQwen3SummaryAssetToInternalFile(name: String): File {
        val output = File(filesDir, "$QWEN3_SUMMARY_EXTERNAL_DIR/$name")
        if (output.isFile && output.length() > 0L) return output
        output.parentFile?.mkdirs()
        application.assets.open("$QWEN3_SUMMARY_ASSET_DIR/$name").use { input ->
            output.outputStream().use { outputStream -> input.copyTo(outputStream) }
        }
        if (!output.isFile || output.length() == 0L) throw IOException("Failed to copy Qwen3 summary asset: $name")
        return output
    }

    private fun triggerAsrAssetDownload() {
        try {
            val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
            val packs = listOf("asr_assets")
            
            assetPackManager.getPackStates(packs).addOnSuccessListener { result ->
                val packsToFetch = packs.filter { packName ->
                    val state = result.packStates()[packName]
                    state?.status() == AssetPackStatus.NOT_INSTALLED
                }
                
                if (packsToFetch.isNotEmpty()) {
                    Log.i(TAG, "Starting automatic download of ASR assets: $packsToFetch")
                    assetPackManager.fetch(packsToFetch)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating ASR asset download", e)
        }
    }

    /**
     * Returns true when the Qwen3 summary model files are already available locally,
     * either bundled in the APK's `assets/qwen3/`, delivered via install-time
     * asset packs (also exposed through `application.assets`), already copied
     * to internal storage, or provided under an external files dir. In those
     * cases the Play Asset Delivery packs are not required and any Play Core
     * "download failed" errors can be safely ignored.
     */
    private fun isQwen3ModelAlreadyAvailable(): Boolean {
        // 1. External / internal directory pre-populated with the model files.
        if (findExternalQwen3SummaryDir() != null) return true

        // 2. Model previously joined into internal storage (from asset packs or a
        //    prior successful copy).
        val joined = File(filesDir, "$QWEN3_SUMMARY_EXTERNAL_DIR/small.bin")
        if (joined.exists() && joined.length() > 1_800_000_000L) return true

        // 3. Whole-APK build: fully joined `small.bin` shipped under `assets/qwen3/`.
        if (QWEN3_SUMMARY_REQUIRED_FILES.all { assetExists("$QWEN3_SUMMARY_ASSET_DIR/$it") }) {
            return true
        }

        // 4. Install-time asset pack layout: parts + tokenizer + templates shipped
        //    under `assets/qwen3/` (part_aa lives in qwen3_assets_1, part_ab in
        //    qwen3_assets_2, both merged into `application.assets` by the build).
        if (isQwen3SplitAssetLayoutAvailable()) {
            return true
        }

        return false
    }

    /**
     * Returns true when the two split model parts and all tokenizer/template
     * files are present in the packaged `application.assets` under
     * `assets/qwen3/`. This is the layout produced by the install-time asset
     * pack modules (`qwen3_assets_1` / `qwen3_assets_2`).
     */
    private fun isQwen3SplitAssetLayoutAvailable(): Boolean {
        if (!assetExists("$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_aa")) return false
        if (!assetExists("$QWEN3_SUMMARY_ASSET_DIR/small.bin.part_ab")) return false
        val nonModelFiles = QWEN3_SUMMARY_REQUIRED_FILES.filter { it != "small.bin" }
        return nonModelFiles.all { assetExists("$QWEN3_SUMMARY_ASSET_DIR/$it") }
    }

    /**
     * Returns a human-readable name for known Play Core `AssetPackErrorCode`
     * values so logcat lines are easy to read when diagnosing "Download failed"
     * banners in the field.
     */
    private fun playCoreErrorName(code: Int): String = when (code) {
        0 -> "NO_ERROR"
        -1 -> "APP_UNAVAILABLE"
        -2 -> "PACK_UNAVAILABLE"
        -3 -> "INVALID_REQUEST"
        -4 -> "DOWNLOAD_NOT_FOUND"
        -5 -> "API_NOT_AVAILABLE"
        -6 -> "NETWORK_ERROR"
        -7 -> "ACCESS_DENIED"
        -8 -> "INSUFFICIENT_STORAGE"
        -9 -> "PLAY_STORE_NOT_FOUND"
        -10 -> "NETWORK_UNRESTRICTED"
        -11 -> "APP_NOT_OWNED"
        -12 -> "INTERNAL_ERROR"
        -13 -> "INTERNAL_ERROR_LEGACY"
        -14 -> "UNRECOGNIZED_INSTALLATION"
        -15 -> "APP_NOT_OWNED_LEGACY"
        -100 -> "PLAY_STORE_NOT_FOUND_LEGACY"
        else -> "UNKNOWN"
    }

    /**
     * Play Core error codes that indicate the app can never receive Play Asset
     * Delivery packs (typically because it was sideloaded / not installed via
     * Play Store, or because the packs have moved to install-time delivery and
     * are therefore not tracked as dynamic packs by Play). When we see one of
     * these we should not surface a scary "download failed" banner if the model
     * is otherwise available.
     */
    private fun isSideloadOrUnavailableErrorCode(code: Int): Boolean = when (code) {
        -1,   // APP_UNAVAILABLE
        -2,   // PACK_UNAVAILABLE – expected for install-time packs queried via Play Core
        -5,   // API_NOT_AVAILABLE
        -9,   // PLAY_STORE_NOT_FOUND
        -11,  // APP_NOT_OWNED
        -14,  // UNRECOGNIZED_INSTALLATION
        -15,  // APP_NOT_OWNED (legacy value)
        -100  // PLAY_STORE_NOT_FOUND (legacy value)
        -> true
        else -> false
    }

    private fun triggerQwen3AssetDownload() {
        // Skip Play Asset Delivery entirely when the model is already bundled or
        // present on disk – this is the default for the whole-package APK build
        // and avoids spurious "download failed" errors on sideloaded installs.
        if (isQwen3ModelAlreadyAvailable()) {
            Log.i(TAG, "Qwen3 model already available locally; skipping asset pack download.")
            lastDownloadErrorCode = null
            runOnUiThread {
                if (::downloadStatusContainer.isInitialized) {
                    downloadStatusContainer.visibility = View.GONE
                }
            }
            return
        }

        try {
            val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
            val packs = listOf("qwen3_assets_1", "qwen3_assets_2")

            assetPackManager.getPackStates(packs).addOnSuccessListener { result ->
                // Log full state so any lingering "Download failed" banner can
                // be diagnosed from logcat: bytes, total, status, errorCode.
                for (name in packs) {
                    val st = result.packStates()[name]
                    if (st == null) {
                        Log.w(TAG, "Qwen3 asset pack '$name' has no state entry")
                    } else {
                        Log.i(TAG, "Qwen3 asset pack '$name' status=${st.status()} " +
                                "errorCode=${st.errorCode()} (${playCoreErrorName(st.errorCode())}) " +
                                "bytesDownloaded=${st.bytesDownloaded()}/${st.totalBytesToDownload()}")
                    }
                }

                val packsToFetch = packs.filter { packName ->
                    val state = result.packStates()[packName]
                    state?.status() == AssetPackStatus.NOT_INSTALLED
                }

                if (packsToFetch.isNotEmpty()) {
                    Log.i(TAG, "Starting automatic download of Qwen3 assets: $packsToFetch")
                    assetPackManager.fetch(packsToFetch).addOnFailureListener { e ->
                        val code = (e as? com.google.android.play.core.assetpacks.AssetPackException)?.errorCode
                        Log.e(TAG, "Fetch failed immediately (code=$code ${code?.let { playCoreErrorName(it) } ?: ""})", e)
                        // Suppress errors that just mean Play Asset Delivery is
                        // unavailable for this install when the model is already
                        // usable via bundled assets.
                        if (code != null && isSideloadOrUnavailableErrorCode(code) &&
                            isQwen3ModelAlreadyAvailable()) {
                            Log.i(TAG, "Ignoring Play Asset Delivery error $code – model already bundled.")
                            lastDownloadErrorCode = null
                        } else if (code != null) {
                            lastDownloadErrorCode = code
                        }
                        updateDownloadStatusUI()
                    }
                }
            }.addOnFailureListener { e ->
                val code = (e as? com.google.android.play.core.assetpacks.AssetPackException)?.errorCode
                Log.e(TAG, "Failed to check Qwen3 asset states on launch (code=$code ${code?.let { playCoreErrorName(it) } ?: ""})", e)
                if (code != null && isSideloadOrUnavailableErrorCode(code) &&
                    isQwen3ModelAlreadyAvailable()) {
                    Log.i(TAG, "Ignoring Play Asset Delivery error $code – model already bundled.")
                    lastDownloadErrorCode = null
                } else if (code != null) {
                    lastDownloadErrorCode = code
                }
                updateDownloadStatusUI()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating Qwen3 asset download", e)
        }
    }

    private fun updateDownloadStatusUI() {
        // If the model is already usable locally (bundled in the APK, present in
        // internal/external storage, or previously assembled from asset packs),
        // hide the download status banner entirely – there is nothing to fetch
        // and any Play Asset Delivery errors are irrelevant.
        if (isQwen3ModelAlreadyAvailable()) {
            runOnUiThread {
                if (::downloadStatusContainer.isInitialized) {
                    downloadStatusContainer.visibility = View.GONE
                }
            }
            return
        }

        val assetPackManager = AssetPackManagerFactory.getInstance(applicationContext)
        val packs = listOf("qwen3_assets_1", "qwen3_assets_2")
        
        assetPackManager.getPackStates(packs).addOnSuccessListener { result ->
            var anyDownloading = false
            var anyFailed = false
            var totalProgress = 0
            var packsCount = 0
            var currentErrorCode = lastDownloadErrorCode ?: 0
            var failedPackName = ""

            for (packName in packs) {
                val state = result.packStates()[packName]
                if (state != null) {
                    val status = state.status()
                    
                    if (status == AssetPackStatus.DOWNLOADING ||
                        status == AssetPackStatus.PENDING ||
                        status == AssetPackStatus.TRANSFERRING) {
                        anyDownloading = true
                        val progress = if (state.totalBytesToDownload() > 0) 
                            (state.bytesDownloaded() * 100 / state.totalBytesToDownload()).toInt() 
                            else 0
                        totalProgress += progress
                        packsCount++
                    } else if (status == AssetPackStatus.FAILED) {
                        anyFailed = true
                        currentErrorCode = state.errorCode()
                        failedPackName = packName
                    }
                }
            }

            runOnUiThread {
                if (anyDownloading) {
                    val avgProgress = if (packsCount > 0) totalProgress / packsCount else 0
                    downloadStatusContainer.visibility = View.VISIBLE
                    downloadStatusText.text = getString(R.string.dashboard_downloading, avgProgress)
                    downloadStatusContainer.setBackgroundResource(R.drawable.status_chip)
                    downloadStatusContainer.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#ECFDF5"))
                } else if (anyFailed) {
                    downloadStatusContainer.visibility = View.VISIBLE
                    if (isSideloadOrUnavailableErrorCode(currentErrorCode)) {
                        // Play Asset Delivery is not available for this install
                        // (typically sideloaded APK). Point the user at the
                        // fallback path instead of showing "download failed".
                        val externalDir = getExternalFilesDir(QWEN3_SUMMARY_EXTERNAL_DIR)
                        val fallbackPath = externalDir?.absolutePath
                            ?: "Android/data/$packageName/files/$QWEN3_SUMMARY_EXTERNAL_DIR"
                        downloadStatusText.text = getString(R.string.dashboard_sideload_error)
                        Log.i(TAG, "Play Asset Delivery unavailable (code=$currentErrorCode). Fallback path: $fallbackPath")
                    } else {
                        // Check if files actually exist despite the error (common in local testing)
                        val pack = assetPackManager.getPackLocation(failedPackName)
                        if (pack != null) {
                            downloadStatusContainer.visibility = View.GONE
                        } else {
                            downloadStatusText.text = getString(R.string.dashboard_download_failed, currentErrorCode)
                        }
                    }
                    downloadStatusContainer.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#FEF2F2"))
                } else {
                    downloadStatusContainer.visibility = View.GONE
                }
            }
        }.addOnFailureListener { e ->
            Log.e(TAG, "Failed to update download status UI", e)
            val code = if (e is com.google.android.play.core.assetpacks.AssetPackException) e.errorCode else lastDownloadErrorCode ?: 0
            runOnUiThread { 
                if (code != 0 && !isSideloadOrUnavailableErrorCode(code)) {
                    downloadStatusContainer.visibility = View.VISIBLE
                    downloadStatusText.text = getString(R.string.dashboard_download_failed, code)
                    downloadStatusContainer.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#FEF2F2"))
                } else {
                    downloadStatusContainer.visibility = View.GONE
                }
            }
        }
    }

    private fun transcribeWithVad(
        samples: FloatArray,
        onLinesUpdated: (List<OfflineLine>) -> Unit = {},
    ): List<OfflineLine> {
        vad.reset()
        val lines = mutableListOf<OfflineLine>()
        var offset = 0
        while (offset + VAD_WINDOW_SIZE <= samples.size) {
            vad.acceptWaveform(samples.copyOfRange(offset, offset + VAD_WINDOW_SIZE))
            offset += VAD_WINDOW_SIZE
            drainOfflineVad(lines, onLinesUpdated)
        }
        if (offset < samples.size) vad.acceptWaveform(samples.copyOfRange(offset, samples.size))
        vad.flush()
        drainOfflineVad(lines, onLinesUpdated)

        if (lines.isEmpty() && samples.isNotEmpty()) {
            val result = decodeResult(samples)
            val rawText = result.text.trim()
            if (rawText.isNotBlank()) {
                lines += OfflineLine(
                    0.0,
                    samples.size.toDouble() / sampleRateInHz,
                    ChineseTextConverter.toTraditional(rawText),
                    AsrLanguage.fromSenseVoiceTag(result.lang, rawText),
                )
                onLinesUpdated(lines.toList())
            }
        }
        vad.reset()
        return lines
    }

    private fun drainOfflineVad(
        lines: MutableList<OfflineLine>,
        onLinesUpdated: (List<OfflineLine>) -> Unit = {},
    ) {
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            val result = decodeResult(segment.samples)
            val rawText = result.text.trim()
            if (rawText.isNotBlank()) {
                val text = ChineseTextConverter.toTraditional(rawText)
                val start = segment.start.toDouble() / sampleRateInHz
                val end = start + segment.samples.size.toDouble() / sampleRateInHz
                lines += OfflineLine(start, end, text, AsrLanguage.fromSenseVoiceTag(result.lang, rawText))
                onLinesUpdated(lines.toList())
            }
        }
    }

    private fun translateOfflineLines(lines: List<OfflineLine>, generation: Long) {
        val translations = MutableList(lines.size) { getString(R.string.translation_pending) }
        lines.forEachIndexed { index, line ->
            LocalTranslationEngine.translate(line.text, line.language, offlineTargetFor(line.language)) { output ->
                runOnUiThread {
                    if (generation != offlineGeneration || index !in translations.indices) return@runOnUiThread
                    translations[index] = output.text
                    setTextAndScroll(offlineTranslationText, formatOfflineTranslations(lines, translations))
                }
            }
        }
    }

    private fun offlineTargetFor(language: AsrLanguage): TargetLanguage = when (language) {
        AsrLanguage.EN -> TargetLanguage.CHINESE_TRADITIONAL
        AsrLanguage.ZH, AsrLanguage.YUE, AsrLanguage.JA, AsrLanguage.KO, AsrLanguage.UNKNOWN -> TargetLanguage.ENGLISH
    }

    private fun startRecording(mode: RecordingMode) {
        if (!modelsReady || isRecording) return
        if (!initMicrophone()) return
        currentRecordingMode = mode
        recordingStartTimeMillis = SystemClock.elapsedRealtime()
        if (mode == RecordingMode.REALTIME) clearRealtime() else clearBidi()
        // Bounded wait so the main thread never ANRs even if another long task
        // is queued on asrExecutor (e.g. offline transcription). Qwen3 summary
        // runs on a separate executor now, but keep this defensive: if the
        // reset can't complete within a short budget we log and proceed, since
        // resetSimulateStreamingState()/vad.reset() are idempotent and the ASR
        // pipeline will still stabilize on the first drained frames.
        val resetFuture = asrExecutor.submit {
            resetSimulateStreamingState()
            vad.reset()
        }
        try {
            resetFuture.get(1500, TimeUnit.MILLISECONDS)
        } catch (t: TimeoutException) {
            Log.w(TAG, "asrExecutor busy; starting recording without waiting for reset", t)
        } catch (t: Throwable) {
            Log.w(TAG, "asrExecutor reset before recording failed", t)
        }
        audioRecord!!.startRecording()
        isRecording = true
        currentRecordingMode = mode
        
        val timeStr = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date())
        val title = (if (mode == RecordingMode.REALTIME) "Realtime " else "BiDi ") + timeStr
        saveActivity(
            type = if (mode == RecordingMode.REALTIME) ActivityType.REALTIME_TRANSCRIPTION_AND_TRANSLATION else ActivityType.CONVERSATION_TRANSLATION,
            title = title
        )

        updateRecordButtons()
        statusText.text = if (mode == RecordingMode.REALTIME) getString(R.string.status_realtime_recording) else getString(R.string.status_bidi_recording)
        recordingThread = thread(start = true) { processSamples(mode) }
    }

    private fun stopRecording() {
        val stoppingMode = currentRecordingMode
        isRecording = false
        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                Unit
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioRecord.stop() failed", e)
            } finally {
                record.release()
            }
        }
        audioRecord = null
        // Drop capture-rate negotiation state; the next start re-negotiates
        // and re-creates the resampler if needed.
        captureResampler?.reset()
        captureResampler = null
        captureSampleRateHz = sampleRateInHz
        recordingThread?.join(1000)
        recordingThread = null

        asrExecutor.execute {
            if (::vad.isInitialized) {
                vad.flush()
                drainRealtimeVadSegments(stoppingMode)
                if (speechStarted && lastPartialText.isNotBlank()) {
                    appendFinalForMode(lastPartialText, lastPartialLanguage, stoppingMode)
                }
                resetSimulateStreamingState()
            }

            runOnUiThread {
                if (stoppingMode == RecordingMode.REALTIME) {
                    val transcript = currentRealtimeTranscriptForSummary()
                    val translation = if (realtimeTranslationSwitch.isChecked) realtimeTranslations.joinToString("\n") else null
                    currentActivityId?.let { id ->
                        addFileToActivity(id, ActivityGeneratedFileKind.TRANSCRIPT, transcript)
                        if (!translation.isNullOrBlank()) {
                            addFileToActivity(id, ActivityGeneratedFileKind.TRANSLATION, translation)
                        }
                    }
                } else if (stoppingMode == RecordingMode.BIDI) {
                    val export = formatBidiExport()
                    currentActivityId?.let { id ->
                        addFileToActivity(id, ActivityGeneratedFileKind.TRANSCRIPT, export)
                    }
                }
            }
        }
        currentRecordingMode = null
        updateRecordButtons()
        statusText.text = when (currentMode) {
            FeatureMode.DASHBOARD -> getString(R.string.status_ready)
            FeatureMode.OFFLINE -> getString(R.string.status_offline_mode)
            FeatureMode.REALTIME -> getString(R.string.status_realtime_mode)
            FeatureMode.BIDI -> getString(R.string.status_bidi_mode)
            FeatureMode.FLOATING -> getString(R.string.status_floating_mode)
        }
    }

    private fun processSamples(mode: RecordingMode) {
        // Read in chunks whose duration matches one VAD window at the target
        // 16 kHz rate (~32 ms). At 48 kHz capture that's 512 * 3 = 1536 samples.
        val readSize = VAD_WINDOW_SIZE * (captureSampleRateHz / sampleRateInHz).coerceAtLeast(1)
        val buffer = ShortArray(readSize)
        while (isRecording && currentRecordingMode == mode) {
            if (!isUsbMicConnected && SystemClock.elapsedRealtime() - recordingStartTimeMillis > RECORDING_LIMIT_MILLIS) {
                runOnUiThread {
                    stopRecording()
                    showUsbMicRequiredAlert()
                }
                break
            }
            val record = audioRecord ?: break
            val ret = try { record.read(buffer, 0, buffer.size) } catch (e: IllegalStateException) { break }
            if (ret > 0) {
                val captured = FloatArray(ret) { buffer[it] / 32768.0f }
                // Resample to 16 kHz for the VAD + recognizer pipeline. If
                // capture already ran at sampleRateInHz, this is a passthrough.
                val samples16k = captureResampler?.process(captured) ?: captured
                if (samples16k.isEmpty()) continue
                asrExecutor.execute { processSimulateStreaming(samples16k, mode) }
            }
        }
    }

    private fun initMicrophone(): Boolean {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION)
            return false
        }

        // Try the preferred (native) capture rate first, then fall back to the
        // 16 kHz processing rate if the device won't open at 48 kHz.
        val rates = intArrayOf(preferredCaptureSampleRateHz, sampleRateInHz)
        for (rate in rates) {
            val numBytes = AudioRecord.getMinBufferSize(rate, channelConfig, audioFormat)
            if (numBytes <= 0) continue

            val record = try {
                AudioRecord(audioSource, rate, channelConfig, audioFormat, numBytes * 2)
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord(mic) @ ${rate}Hz threw", t)
                null
            }

            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                audioRecord = record
                captureSampleRateHz = rate
                captureResampler = AudioResampler.forCaptureRate(rate)
                Log.i(
                    TAG,
                    "Mic AudioRecord opened @ ${rate}Hz " +
                        "(resampling to ${sampleRateInHz}Hz: ${captureResampler != null})",
                )
                // Force routing to the USB mic when one is present so Android doesn't
                // fall back to the built-in mic even though a USB audio input exists.
                val preferred = if (::usbMicDetector.isInitialized) usbMicDetector.getPreferredUsbAudioInput() else null
                if (preferred != null) {
                    val ok = record.setPreferredDevice(preferred)
                    Log.d(TAG, "setPreferredDevice(USB) => $ok")
                }
                return true
            } else {
                record?.release()
            }
        }
        return false
    }

    private fun resetSimulateStreamingState() {
        audioBuffer.clear()
        vadOffset = 0
        speechStarted = false
        speechStartIndex = -1
        lastDecodeTimeSeconds = 0.0
        lastPartialDecodeCostSeconds = 0.0
        lastPartialText = ""
        lastPartialLanguage = AsrLanguage.UNKNOWN
        // Drop any streaming FIR history from a previous session so the first
        // ~1 ms of the new session isn't smeared with stale samples.
        captureResampler?.reset()
    }

    private fun processSimulateStreaming(samples: FloatArray, mode: RecordingMode) {
        if (!::recognizer.isInitialized || !::vad.isInitialized) return
        samples.forEach { audioBuffer.add(it) }

        while (vadOffset + VAD_WINDOW_SIZE <= audioBuffer.size) {
            val chunk = audioBuffer.toFloatArray(vadOffset, vadOffset + VAD_WINDOW_SIZE)
            vad.acceptWaveform(chunk)
            vadOffset += VAD_WINDOW_SIZE
            if (!speechStarted && vad.isSpeechDetected()) {
                speechStarted = true
                // Anchor the utterance start ~PRE_ROLL_WINDOWS windows before
                // the point where Silero decided speech began. Silero has
                // 50-150 ms of onset latency; without this back-off we'd cut
                // off the first phoneme of the utterance and SenseVoice would
                // decode a truncated onset (missing first syllable / wrong
                // language tag). Clamp to 0 so the very first utterance in a
                // session doesn't underflow the buffer.
                val detectionEnd = vadOffset
                val backoff = PRE_ROLL_WINDOWS * VAD_WINDOW_SIZE
                speechStartIndex = maxOf(0, detectionEnd - backoff)
                lastDecodeTimeSeconds = nowSeconds()
            }
        }
        if (!speechStarted) trimPreRoll()
        maybeDecodePartial(mode)
        drainRealtimeVadSegments(mode)
    }

    private fun trimPreRoll() {
        val cap = PRE_ROLL_WINDOWS * VAD_WINDOW_SIZE
        if (audioBuffer.size > cap) {
            val drop = audioBuffer.size - cap
            audioBuffer.subList(0, drop).clear()
            vadOffset = maxOf(0, vadOffset - drop)
            if (speechStartIndex >= 0) speechStartIndex = maxOf(0, speechStartIndex - drop)
        }
    }

    private fun maybeDecodePartial(mode: RecordingMode) {
        if (!speechStarted || audioBuffer.isEmpty()) return
        val now = nowSeconds()
        val bufferSeconds = audioBuffer.size.toDouble() / sampleRateInHz
        val due = now - lastDecodeTimeSeconds > maxOf(PARTIAL_DECODE_INTERVAL_SECONDS, lastPartialDecodeCostSeconds)
        if (bufferSeconds <= PARTIAL_DECODE_MAX_SECONDS && due) {
            // Decode from the utterance-start index rather than the last 3 s
            // of the buffer. SenseVoice is a non-streaming offline model and
            // degrades badly on arbitrarily truncated left context: cutting
            // mid-syllable causes wrong first tokens, wrong language tag, and
            // dropped / hallucinated words. Feeding it from the recorded
            // onset (with PRE_ROLL_WINDOWS of pre-roll baked in) matches what
            // it was trained on and matches how offline mode decodes VAD
            // segments -- so realtime partials should now be as accurate as
            // offline transcription for the same audio.
            val fallbackStart = maxOf(0, audioBuffer.size - (PARTIAL_TAIL_SECONDS * sampleRateInHz).toInt())
            val start = if (speechStartIndex in 0 until audioBuffer.size) speechStartIndex else fallbackStart
            val tail = audioBuffer.toFloatArray(start, audioBuffer.size)
            val t0 = nowSeconds()
            val result = decodeResult(tail)
            lastPartialDecodeCostSeconds = nowSeconds() - t0
            val rawText = result.text.trim()
            val text = ChineseTextConverter.toTraditional(rawText)
            if (text.isNotBlank() && text != lastPartialText) {
                val lang = AsrLanguage.fromSenseVoiceTag(result.lang, rawText)
                lastPartialText = text
                lastPartialLanguage = lang
                updatePartialForMode(text, lang, mode)
            }
            lastDecodeTimeSeconds = now
        } else if (bufferSeconds > PARTIAL_DECODE_MAX_SECONDS && lastDecodeTimeSeconds != Double.POSITIVE_INFINITY) {
            lastDecodeTimeSeconds = Double.POSITIVE_INFINITY
        }
    }

    private fun drainRealtimeVadSegments(mode: RecordingMode?) {
        while (::vad.isInitialized && !vad.empty()) {
            val segment = vad.front()
            vad.pop()
            val result = decodeResult(segment.samples)
            val rawText = result.text.trim()
            if (rawText.isNotBlank()) {
                val text = ChineseTextConverter.toTraditional(rawText)
                val lang = AsrLanguage.fromSenseVoiceTag(result.lang, rawText)
                appendFinalForMode(text, lang, mode)
            }
            audioBuffer.clear()
            vadOffset = 0
            speechStarted = false
            speechStartIndex = -1
            lastPartialText = ""
            lastPartialLanguage = AsrLanguage.UNKNOWN
            lastDecodeTimeSeconds = 0.0
            lastPartialDecodeCostSeconds = 0.0
        }
    }

    private fun decodeResult(samples: FloatArray): OfflineRecognizerResult {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRateInHz)
            recognizer.decode(stream)
            recognizer.getResult(stream)
        } finally {
            stream.release()
        }
    }

    private fun ArrayList<Float>.toFloatArray(start: Int, end: Int): FloatArray {
        val out = FloatArray(end - start)
        for (i in start until end) out[i - start] = this[i]
        return out
    }

    private fun nowSeconds(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000_000.0

    private fun clearRealtime() {
        realtimeSentences.clear()
        realtimeTranslations.clear()
        realtimePartial = ""
        realtimeSummaryText = ""
        realtimeGeneration++
        realtimeSummaryGeneration++
        refreshRealtimeViews()
    }

    private fun selectRealtimeOutputMode(mode: RealtimeOutputMode) {
        realtimeOutputMode = mode
        refreshRealtimeViews()
    }

    private fun clearBidi() {
        bidiLeftEntries.clear()
        bidiRightEntries.clear()
        bidiLeftTemp = ""
        bidiRightTemp = ""
        bidiGeneration++
        refreshBidiViews()
    }

    private fun updatePartialForMode(text: String, language: AsrLanguage, mode: RecordingMode) {
        runOnUiThread {
            if (mode == RecordingMode.REALTIME) {
                realtimePartial = text
                refreshRealtimeViews()
            } else {
                when (language.panelSide) {
                    PanelSide.LEFT -> { bidiLeftTemp = text; bidiRightTemp = "" }
                    PanelSide.RIGHT -> { bidiRightTemp = text; bidiLeftTemp = "" }
                }
                refreshBidiViews()
            }
        }
    }

    private fun currentUiLocale(): Locale {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            resources.configuration.locale
        } ?: Locale.getDefault()
    }

    private fun resolvedAsrLanguageTag(): String =
        realtimeAsrLanguage.resolveTag(currentUiLocale())

    /**
     * Returns the SenseVoice `language` tag that the recognizer should be
     * built with for the given [mode]. The user-selected ASR language only
     * applies to Realtime and Offline ASR. BiDi conversation mode always uses
     * auto-detect ("") so it can route utterances by detected script /
     * language, and Floating captions keep their existing behavior (auto).
     */
    private fun desiredRecognizerLanguageForMode(mode: FeatureMode): String = when (mode) {
        FeatureMode.REALTIME, FeatureMode.OFFLINE -> resolvedAsrLanguageTag()
        FeatureMode.BIDI, FeatureMode.FLOATING, FeatureMode.DASHBOARD -> ""
    }

    private fun ensureRecognizerLanguageForMode(mode: FeatureMode) {
        val assets = lastSenseVoiceAssets ?: return
        if (!modelsReady) return
        val desiredLang = desiredRecognizerLanguageForMode(mode)
        val desiredBidiVad = mode == FeatureMode.BIDI
        val langChanged = desiredLang != currentRecognizerLanguage
        val vadChanged = desiredBidiVad != currentVadProfileIsBidi
        if (!langChanged && !vadChanged) return
        rebuildRecognizerAsync(assets, desiredLang)
    }

    private fun rebuildRecognizerAsync(assets: SenseVoiceAssetPaths, desiredLanguage: String) {
        if (isRecording) stopRecording()
        modelsReady = false
        realtimeRecordButton.isEnabled = false
        bidiRecordButton.isEnabled = false
        runOfflineButton.isEnabled = false
        statusText.text = getString(R.string.realtime_settings_reloading)
        asrExecutor.execute {
            try {
                if (::recognizer.isInitialized) try { recognizer.release() } catch (_: Exception) {}
                if (::vad.isInitialized) try { vad.release() } catch (_: Exception) {}
                // initRecognizers reads currentMode, and currentMode maps to
                // `desiredLanguage` via desiredRecognizerLanguageForMode()
                // whenever this path is taken.
                initRecognizers(assets)
                modelsReady = true
                runOnUiThread {
                    statusText.text = getString(R.string.status_ready)
                    realtimeRecordButton.isEnabled = true
                    bidiRecordButton.isEnabled = true
                    runOfflineButton.isEnabled = pickedAudioUri != null
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to reinit recognizer (desiredLanguage='$desiredLanguage')", e)
                runOnUiThread {
                    statusText.text = getString(R.string.status_model_error, e.toString())
                }
            }
        }
    }

    private fun applyAsrLanguageChange(newLanguage: AsrRecognitionLanguage) {
        if (newLanguage == realtimeAsrLanguage) return
        realtimeAsrLanguage = newLanguage
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_REALTIME_ASR_LANGUAGE, newLanguage.name)
            .apply()

        // The setting only affects Realtime / Offline ASR modes. If we're in
        // BiDi or Floating or the dashboard, defer the rebuild until the user
        // enters an affected mode.
        ensureRecognizerLanguageForMode(currentMode)
    }

    private fun showRealtimeSettingsDialog() {
        val context = androidx.appcompat.view.ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_DayNight_Dialog)
        val dialogView = layoutInflater.cloneInContext(context).inflate(R.layout.dialog_realtime_settings, null)
        val dialog = AlertDialog.Builder(context).setView(dialogView).create()

        dialogView.findViewById<TextView>(R.id.realtime_settings_title_text)
            ?.setText(R.string.realtime_settings_title)
        dialogView.findViewById<TextView>(R.id.realtime_settings_asr_language_label)
            ?.setText(R.string.realtime_settings_asr_language_label)
        dialogView.findViewById<TextView>(R.id.realtime_settings_asr_language_hint)
            ?.setText(R.string.realtime_settings_asr_language_hint)

        val currentUiLangText = dialogView.findViewById<TextView>(R.id.realtime_settings_current_ui_language_text)
        val locale = currentUiLocale()
        val displayLangTag = locale.toLanguageTag()
        val followUiTag = AsrRecognitionLanguage.FOLLOW_UI.resolveTag(locale)
            .ifEmpty { getString(R.string.asr_language_auto) }
        currentUiLangText?.text = getString(
            R.string.realtime_settings_current_ui_language,
            displayLangTag,
            followUiTag,
        )

        val spinner = dialogView.findViewById<Spinner>(R.id.realtime_settings_asr_spinner)
        val options = AsrRecognitionLanguage.values()
        val labels = options.map { getString(it.displayNameRes) }.toTypedArray()
        val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(options.indexOf(realtimeAsrLanguage).coerceAtLeast(0))

        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = options[position]
                applyAsrLanguageChange(chosen)
                val newTag = chosen.resolveTag(locale).ifEmpty { getString(R.string.asr_language_auto) }
                currentUiLangText?.text = getString(
                    R.string.realtime_settings_current_ui_language,
                    displayLangTag,
                    newTag,
                )
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        dialogView.findViewById<Button>(R.id.realtime_settings_done_button)
            ?.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showBidiSettingsDialog() {
        val context = androidx.appcompat.view.ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_DayNight_Dialog)
        val dialogView = layoutInflater.cloneInContext(context).inflate(R.layout.dialog_bidi_settings, null)
        val dialog = AlertDialog.Builder(context)
            .setView(dialogView)
            .create()

        // Explicitly set text from resources to ensure localization is applied correctly
        dialogView.findViewById<TextView>(R.id.bidi_settings_title_text)?.setText(R.string.bidi_settings_title)
        dialogView.findViewById<Button>(R.id.dialog_done_button)?.setText(R.string.done)
        dialogView.findViewById<TextView>(R.id.bidi_settings_layout_label)?.setText(R.string.bidi_settings_layout)
        dialogView.findViewById<TextView>(R.id.bidi_settings_swap_label)?.setText(R.string.bidi_settings_swap)
        dialogView.findViewById<TextView>(R.id.bidi_settings_swap_hint_text)?.setText(R.string.bidi_settings_swap_hint)
        dialogView.findViewById<TextView>(R.id.bidi_settings_left_target_label)?.setText(R.string.bidi_settings_left_target)
        dialogView.findViewById<TextView>(R.id.bidi_settings_right_target_label)?.setText(R.string.bidi_settings_right_target)
        
        // Find language labels by ID (I should add these IDs to the layout)
        dialogView.findViewById<TextView>(R.id.bidi_settings_left_lang_label)?.setText(R.string.bidi_settings_target_lang)
        dialogView.findViewById<TextView>(R.id.bidi_settings_right_lang_label)?.setText(R.string.bidi_settings_target_lang)

        val swapSwitch = dialogView.findViewById<CompoundButton>(R.id.dialog_swap_switch)
        val leftSpinner = dialogView.findViewById<Spinner>(R.id.dialog_left_spinner)
        val rightSpinner = dialogView.findViewById<Spinner>(R.id.dialog_right_spinner)
        val doneButton = dialogView.findViewById<Button>(R.id.dialog_done_button)

        swapSwitch.isChecked = isPanelSwapped
        val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, TargetLanguage.displayNames())
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        leftSpinner.adapter = adapter
        rightSpinner.adapter = adapter
        leftSpinner.setSelection(bidiLeftTarget.ordinal)
        rightSpinner.setSelection(bidiRightTarget.ordinal)

        swapSwitch.setOnCheckedChangeListener { _, isChecked ->
            isPanelSwapped = isChecked
            refreshBidiViews()
        }

        val spinnerListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (parent === leftSpinner) {
                    bidiLeftTarget = TargetLanguage.fromPosition(position)
                } else if (parent === rightSpinner) {
                    bidiRightTarget = TargetLanguage.fromPosition(position)
                }
                refreshBidiViews()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        leftSpinner.onItemSelectedListener = spinnerListener
        rightSpinner.onItemSelectedListener = spinnerListener

        doneButton.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun appendFinalForMode(text: String, language: AsrLanguage, mode: RecordingMode?) {
        runOnUiThread {
            if (mode == RecordingMode.BIDI) {
                val chunks = splitTextByLanguage(text, language)
                for (chunk in chunks.ifEmpty { listOf(LanguageChunk(language, text)) }) {
                    val target = if (chunk.language.panelSide == PanelSide.LEFT) bidiLeftTarget else bidiRightTarget
                    val entry = BidiEntry(chunk.text, getString(R.string.translation_pending), chunk.language)
                    val targetEntries = if (chunk.language.panelSide == PanelSide.LEFT) bidiLeftEntries else bidiRightEntries
                    targetEntries += entry
                    val generation = bidiGeneration
                    LocalTranslationEngine.translate(chunk.text, chunk.language, target) { output ->
                        runOnUiThread {
                            if (generation == bidiGeneration && targetEntries.contains(entry)) {
                                entry.translation = output.text
                                refreshBidiViews()
                            }
                        }
                    }
                }
                bidiLeftTemp = ""
                bidiRightTemp = ""
                refreshBidiViews()
            } else {
                realtimeSentences += text
                realtimePartial = ""
                if (realtimeTranslationSwitch.isChecked) {
                    val target = realtimeTarget()
                    val index = realtimeTranslations.size
                    val generation = realtimeGeneration
                    realtimeTranslations += getString(R.string.translation_pending)
                    LocalTranslationEngine.translate(text, language, target) { output ->
                        runOnUiThread {
                            if (generation == realtimeGeneration && index in realtimeTranslations.indices) {
                                realtimeTranslations[index] = output.text
                                refreshRealtimeViews()
                            }
                        }
                    }
                }
                refreshRealtimeViews()
            }
        }
    }

    private fun refreshRealtimeViews() {
        val transcript = currentRealtimeTranscriptDisplay()
        setTextAndScroll(realtimeTranscriptText, transcript.ifBlank { getString(R.string.realtime_transcript_hint) })

        realtimeTranslationTabButton.isSelected = realtimeOutputMode == RealtimeOutputMode.TRANSLATION
        realtimeSummaryTabButton.isSelected = realtimeOutputMode == RealtimeOutputMode.SUMMARY
        realtimeTranslationSwitch.visibility = if (realtimeOutputMode == RealtimeOutputMode.TRANSLATION) View.VISIBLE else View.GONE
        realtimeTargetSpinner.visibility = if (realtimeOutputMode == RealtimeOutputMode.TRANSLATION) View.VISIBLE else View.GONE
        realtimeSummaryButton.visibility = if (realtimeOutputMode == RealtimeOutputMode.SUMMARY) View.VISIBLE else View.GONE
        realtimeSummaryButton.isEnabled = !isRealtimeSummaryProcessing && currentRealtimeTranscriptForSummary().isNotBlank()

        if (realtimeOutputMode == RealtimeOutputMode.TRANSLATION) {
            realtimeOutputTitle.text = getString(R.string.translation)
            val translationText = if (!realtimeTranslationSwitch.isChecked) {
                getString(R.string.translation_disabled)
            } else if (realtimeTranslations.isEmpty()) {
                getString(R.string.realtime_translation_hint)
            } else {
                realtimeTranslations.takeLast(MAX_SENTENCES).joinToString("\n")
            }
            setTextAndScroll(realtimeTranslationText, translationText)
        } else {
            realtimeOutputTitle.text = getString(R.string.summary_title)
            if (!isRealtimeSummaryProcessing) {
                val summaryText = realtimeSummaryText.ifBlank {
                    if (transcript.isBlank()) getString(R.string.realtime_summary_no_transcript) else getString(R.string.realtime_summary_hint)
                }
                setTextAndScroll(realtimeTranslationText, summaryText)
            }
        }
        copyRealtimeButton.isEnabled = transcript.isNotBlank()
        shareRealtimeButton.isEnabled = transcript.isNotBlank()
        shareRealtimeSummaryButton.isEnabled = realtimeOutputMode == RealtimeOutputMode.SUMMARY && 
            !isRealtimeSummaryProcessing && realtimeSummaryText.isNotBlank() && 
            realtimeSummaryText != getString(R.string.summary_processing) &&
            !realtimeSummaryText.startsWith(getString(R.string.summary_prefill_progress).substringBefore("%"))
    }

    private fun currentRealtimeTranscriptDisplay(): String = buildString {
        append(realtimeSentences.takeLast(MAX_SENTENCES).joinToString("\n"))
        if (realtimePartial.isNotBlank()) {
            if (isNotEmpty()) append('\n')
            append(realtimePartial)
        }
    }

    private fun currentRealtimeTranscriptForSummary(): String = buildString {
        append(realtimeSentences.joinToString("\n"))
        if (realtimePartial.isNotBlank()) {
            if (isNotEmpty()) append('\n')
            append(realtimePartial)
        }
    }

    private fun refreshBidiViews() {
        val leftDisplay = if (isPanelSwapped) bidiRightEntries else bidiLeftEntries
        val rightDisplay = if (isPanelSwapped) bidiLeftEntries else bidiRightEntries
        val leftTemp = if (isPanelSwapped) bidiRightTemp else bidiLeftTemp
        val rightTemp = if (isPanelSwapped) bidiLeftTemp else bidiRightTemp
        val zhKoTitle = getString(R.string.bidi_left_panel_title, bidiLeftTarget.displayName)
        val enJaTitle = getString(R.string.bidi_right_panel_title, bidiRightTarget.displayName)
        setTextAndScroll(bidiLeftText, formatBidiPanel(if (isPanelSwapped) enJaTitle else zhKoTitle, leftDisplay, leftTemp))
        setTextAndScroll(bidiRightText, formatBidiPanel(if (isPanelSwapped) zhKoTitle else enJaTitle, rightDisplay, rightTemp))
        copyBidiButton.isEnabled = bidiLeftEntries.isNotEmpty() || bidiRightEntries.isNotEmpty()
    }

    private fun formatBidiPanel(title: String, entries: List<BidiEntry>, temp: String): String {
        if (entries.isEmpty() && temp.isBlank()) return "$title\n\n${getString(R.string.bidi_panel_hint)}"
        return buildString {
            append(title).append("\n\n")
            entries.forEachIndexed { index, entry ->
                append(index + 1).append(". [").append(entry.sourceLanguage.displayTag).append("] ")
                    .append(entry.source).append('\n')
                append("   ").append(entry.translation).append("\n\n")
            }
            if (temp.isNotBlank()) append("… ").append(temp)
        }
    }

    private fun formatBidiExport(): String = buildString {
        append(formatBidiPanel(getString(R.string.bidi_left_panel_title, bidiLeftTarget.displayName), bidiLeftEntries, ""))
        append("\n\n")
        append(formatBidiPanel(getString(R.string.bidi_right_panel_title, bidiRightTarget.displayName), bidiRightEntries, ""))
    }

    private fun formatOfflineLines(lines: List<OfflineLine>): String {
        return lines.joinToString("\n") { line ->
            "[${formatTime(line.startSeconds)} - ${formatTime(line.endSeconds)}] ${line.text}"
        }
    }

    private fun formatSummaryTranscript(lines: List<OfflineLine>): String {
        return lines.joinToString("\n") { line -> line.text }
    }

    private fun formatOfflineTranslations(lines: List<OfflineLine>, translations: List<String>): String {
        return lines.mapIndexed { index, line ->
            val translatedText = translations.getOrElse(index) { getString(R.string.translation_pending) }
            "[${formatTime(line.startSeconds)} - ${formatTime(line.endSeconds)}] $translatedText"
        }.joinToString("\n")
    }

    private fun formatOfflineExport(): String {
        return getString(
            R.string.offline_export_template,
            offlineResultText.text.toString(),
            offlineTranslationText.text.toString(),
        )
    }

    private fun formatTime(seconds: Double): String {
        val totalMs = (seconds * 1000).toLong()
        val minutes = totalMs / 60000
        val secs = (totalMs % 60000) / 1000
        val ms = totalMs % 1000
        return "%02d:%02d.%03d".format(Locale.US, minutes, secs, ms)
    }

    private fun updateRecordButtons() {
        realtimeRecordButton.text = if (isRecording && currentRecordingMode == RecordingMode.REALTIME) getString(R.string.stop) else getString(R.string.start)
        bidiRecordButton.text = if (isRecording && currentRecordingMode == RecordingMode.BIDI) getString(R.string.stop) else getString(R.string.start)
        realtimeRecordButton.isEnabled = modelsReady && (!isRecording || currentRecordingMode == RecordingMode.REALTIME)
        bidiRecordButton.isEnabled = modelsReady && (!isRecording || currentRecordingMode == RecordingMode.BIDI)
    }

    private fun realtimeTarget(): TargetLanguage = TargetLanguage.fromPosition(realtimeTargetSpinner.selectedItemPosition)

    private fun copyText(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
    }

    private fun checkUsbMic() {
        if (::usbMicDetector.isInitialized) usbMicDetector.refresh()
    }

    private fun showUsbMicRequiredAlert() {
        AlertDialog.Builder(this)
            .setTitle(R.string.usb_mic_required_alert_title)
            .setMessage(R.string.usb_mic_required_alert_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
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
            }
            startActivity(Intent.createChooser(intent, fileName))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share file", e)
            Toast.makeText(this, "Failed to share file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }

    private fun android.content.ContentResolver.takePersistableUriPermissionIfPossible(uri: Uri, flags: Int) {
        try {
            val takeFlags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (takeFlags != 0) takePersistableUriPermission(uri, takeFlags)
        } catch (_: SecurityException) {
        }
    }

    private fun refreshActivityList() {
        val activities = activityManager.getActivities()
        activityAdapter.updateItems(activities)
        recentActivityHintView.visibility = if (activities.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun saveActivity(
        type: ActivityType,
        title: String,
        transcript: String? = null,
        translation: String? = null,
        summary: String? = null
    ) {
        val activity = ActivityItem(
            type = type,
            title = title,
            subtitle = when (type) {
                ActivityType.OFFLINE_TRANSCRIPTION -> getString(R.string.activity_offline)
                ActivityType.REALTIME_TRANSCRIPTION_AND_TRANSLATION -> getString(R.string.activity_realtime)
                ActivityType.CONVERSATION_TRANSLATION -> getString(R.string.activity_bidi)
                ActivityType.DICTATION_INPUT -> getString(R.string.activity_dictation)
            },
            transcriptPreview = transcript?.take(100)
        )

        val logDir = File(filesDir, "activity_logs/${activity.id}")
        logDir.mkdirs()

        if (!transcript.isNullOrBlank()) {
            val file = File(logDir, "transcript.txt")
            file.writeText(transcript)
            activity.generatedFiles.add(ActivityGeneratedFile(
                kind = ActivityGeneratedFileKind.TRANSCRIPT,
                fileName = getString(R.string.file_transcript),
                filePath = file.absolutePath
            ))
        }

        if (!translation.isNullOrBlank()) {
            val file = File(logDir, "translation.txt")
            file.writeText(translation)
            activity.generatedFiles.add(ActivityGeneratedFile(
                kind = ActivityGeneratedFileKind.TRANSLATION,
                fileName = getString(R.string.file_translation),
                filePath = file.absolutePath
            ))
        }

        if (!summary.isNullOrBlank()) {
            val file = File(logDir, "summary.txt")
            file.writeText(summary)
            activity.generatedFiles.add(ActivityGeneratedFile(
                kind = ActivityGeneratedFileKind.SUMMARY,
                fileName = getString(R.string.file_summary),
                filePath = file.absolutePath
            ))
        }

        activityManager.addActivity(activity)
        currentActivityId = activity.id
        runOnUiThread { refreshActivityList() }
    }

    private fun addFileToActivity(activityId: String, kind: ActivityGeneratedFileKind, content: String) {
        if (content.isBlank()) return
        val logDir = File(filesDir, "activity_logs/$activityId")
        logDir.mkdirs()
        val fileName = when (kind) {
            ActivityGeneratedFileKind.TRANSCRIPT -> "transcript.txt"
            ActivityGeneratedFileKind.TRANSLATION -> "translation.txt"
            ActivityGeneratedFileKind.SUMMARY -> "summary.txt"
            ActivityGeneratedFileKind.OTHER -> "other.txt"
        }
        val file = File(logDir, fileName)
        file.writeText(content)
        
        val displayName = when (kind) {
            ActivityGeneratedFileKind.TRANSCRIPT -> getString(R.string.file_transcript)
            ActivityGeneratedFileKind.TRANSLATION -> getString(R.string.file_translation)
            ActivityGeneratedFileKind.SUMMARY -> getString(R.string.file_summary)
            ActivityGeneratedFileKind.OTHER -> getString(R.string.done)
        }
        
        activityManager.addGeneratedFile(activityId, ActivityGeneratedFile(
            kind = kind,
            fileName = displayName,
            filePath = file.absolutePath
        ))
        runOnUiThread { refreshActivityList() }
    }

    private fun showActivityDetailsDialog(item: ActivityItem) {
        val options = item.generatedFiles.map { it.fileName }.toTypedArray()
        if (options.isEmpty()) {
            Toast.makeText(this, "No files available", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(options) { _, which ->
                val file = item.generatedFiles[which]
                showFileContentDialog(file)
            }
            .setNegativeButton(R.string.done, null)
            .setNeutralButton("Delete") { _, _ ->
                activityManager.deleteActivity(item.id)
                refreshActivityList()
            }
            .show()
    }

    private fun showFileContentDialog(file: ActivityGeneratedFile) {
        val content = try {
            File(file.filePath).readText()
        } catch (e: Exception) {
            "Error reading file: ${e.message}"
        }

        val textView = TextView(this).apply {
            text = content
            setPadding(48, 24, 48, 24)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.secure_text_primary))
        }
        val scrollView = ScrollView(this).apply {
            addView(textView)
        }

        AlertDialog.Builder(this)
            .setTitle(file.fileName)
            .setView(scrollView)
            .setPositiveButton(R.string.copy) { _, _ ->
                copyText(file.fileName, content)
            }
            .setNeutralButton(R.string.share) { _, _ ->
                shareLogFile(file)
            }
            .setNegativeButton(R.string.done, null)
            .show()
    }

    private fun shareLogFile(file: ActivityGeneratedFile) {
        val logFile = File(file.filePath)
        if (!logFile.exists()) return

        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", logFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, file.fileName)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, file.fileName))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share log file", e)
            Toast.makeText(this, "Failed to share file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
