//
//  FloatingOverlayView.swift
//  SherpaOnnx (SecureTalk port — ios-swift target)
//
//  "Hidden mode" feature — once started, the user taps "啟動懸浮字幕"
//  and switches to YouTube / Safari / any other app. Picture-in-Picture
//  keeps a small bilingual subtitle window pinned over the foreground
//  app, fed by SenseVoice ASR (mic input) and Apple Translation.
//
//  iOS does NOT permit true cross-app overlays, so PiP is the closest
//  legitimate mechanism. Audio is captured from the device microphone
//  while the host app (YouTube, etc.) plays through the speaker — the
//  mic picks up the speaker output, which the SenseVoice pipeline
//  transcribes. For a cleaner signal users can use a loopback cable
//  or wired-mic setup; we document this limitation in the UI.
//

import AVFoundation
import ReplayKit
import SwiftUI
import UIKit
#if canImport(Translation)
import Translation
#endif

/// Where the audio fed into ASR comes from.
///   - `.microphone`: device mic via AVAudioEngine. Picks up speaker output
///     (the original behaviour). Requires audio to be audible to the mic.
///   - `.systemAudio`: cross-process capture via the Broadcast Upload
///     Extension. Receives a clean digital tap of whatever the system is
///     mixing for foreground apps (YouTube, Safari, Music, …) — earbuds /
///     wired headphones can stay in place because the user no longer has
///     to play audio through the speaker.
enum AudioSource: String, CaseIterable, Identifiable {
    case microphone = "麥克風"
    case systemAudio = "系統音訊"
    var id: String { rawValue }
  var displayName: String { L10n.string(rawValue) }
    var systemImage: String {
        switch self {
        case .microphone: return "mic.fill"
        case .systemAudio: return "speaker.wave.2.bubble.fill"
        }
    }
}

struct FloatingOverlayView: View {
    /// Mic-driven recognizer (lazy-loaded by AVAudioEngine on init).
    @ObservedObject private var asrMic: SenseVoiceStreamingViewModel
    /// External-source recognizer (no mic; pumped from `SystemAudioReader`).
    /// Carries its own SenseVoice + Silero VAD state so transcripts don't
    /// bleed across source switches.
    @ObservedObject private var asrSystem: SenseVoiceStreamingViewModel
    @ObservedObject private var sysReader: SystemAudioReader
    @ObservedObject private var pip: TranscriptPiPController
    @EnvironmentObject var activityManager: ActivityManager
    @EnvironmentObject var appSettings: AppSettings

    @State private var audioSource: AudioSource = .microphone
    @State private var targetLanguage: TargetLanguage = .chinese
    @State private var translationEnabled: Bool = true
    @State private var sessionStart: Date?
    @State private var lastTranslation: String = ""
    @State private var detectedSource: DetectedLanguage = .unknown
    @State private var timeLimitAlertMessage: String?

    /// Bundle ID of the Broadcast Upload Extension. **Must exactly match**
    /// the `PRODUCT_BUNDLE_IDENTIFIER` of your Broadcast Upload Extension
    /// target in Xcode (Target → General → Bundle Identifier).
    ///
    /// The host app's bundle ID is `com.securetalk-ios.app`, so the
    /// extension's bundle ID **must** start with that prefix, e.g.
    /// `com.securetalk-ios.app.SecureTalkiOSBroadcast`.
    ///
    /// Note: the *display name* of the app (e.g. "SecureTalkiOS") does
    /// not influence the picker — only bundle IDs do. If the picker sheet
    /// is empty, your extension target was never created/embedded; this
    /// constant only controls which row is *pre-selected*, not which
    /// rows appear.
    private let broadcastExtensionBundleID = "com.securetalk-ios.app.SecureTalkiOSBroadcast"

    @MainActor
    init(asrMic: SenseVoiceStreamingViewModel,
         asrSystem: SenseVoiceStreamingViewModel,
         sysReader: SystemAudioReader,
         pip: TranscriptPiPController) {
        self.asrMic = asrMic
        self.asrSystem = asrSystem
        self.sysReader = sysReader
        self.pip = pip
    }

    /// The currently-active recognizer (mic or system audio).
    private var asr: SenseVoiceStreamingViewModel {
        audioSource == .microphone ? asrMic : asrSystem
    }

    private var isTranscribing: Bool {
        asr.status == .recording
    }

    var body: some View {
        VStack(spacing: 12) {
            header
            preview
            controls
            footer
        }
        .padding(16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .onAppear {
            resumePiPModeResources()
        }
        .onDisappear {
            suspendPiPModeResources()
        }
        // Push transcript text into the PiP frame whenever ASR updates.
        .onChange(of: asr.subtitles) { newValue in
            let head = newValue.suffix(80)
            print("[FloatPiP] ASR.subtitles changed len=\(newValue.count) tail=\"\(head)\"")
            updatePiPText(transcript: newValue, translation: lastTranslation)
        }
        .onChange(of: lastTranslation) { newValue in
            let head = newValue.suffix(80)
            print("[FloatPiP] translation changed len=\(newValue.count) tail=\"\(head)\"")
            updatePiPText(transcript: asr.subtitles, translation: newValue)
        }
        .onChange(of: asr.status) { newStatus in
            print("[FloatPiP] ASR status → \(newStatus)")
        }
        .onChange(of: asrMic.errorMessage) { message in
            presentTimeLimitAlertIfNeeded(message)
        }
        .onChange(of: asrSystem.errorMessage) { message in
            presentTimeLimitAlertIfNeeded(message)
        }
        .onChange(of: audioSource) { newSource in
            // Stop whichever model was running and clear screen so the
            // user doesn't see stale subtitles from the previous source.
            print("[FloatPiP] audio source switched → \(newSource.rawValue)")
            asrMic.stop()
            asrSystem.stop()
            lastTranslation = ""
        }
        .modifier(TranslationDriverIfAvailable(
            sentences: asr.sentences,
            targetLanguage: targetLanguage,
            enabled: translationEnabled,
            onTranslation: { translated, source in
                lastTranslation = translated
                detectedSource = source
            }))
        .alert(
            ASRUsagePolicy.timeLimitAlertTitle,
            isPresented: Binding(
                get: { timeLimitAlertMessage != nil },
                set: { if !$0 { timeLimitAlertMessage = nil } }
            )
        ) {
            Button(L10n.string("好"), role: .cancel) { }
        } message: {
            Text(timeLimitAlertMessage ?? "")
        }
    }

    // MARK: - Sub-views

    private var header: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("懸浮字幕模式")
                .font(.system(size: 22, weight: .bold))
            Text("啟動後可切換至 YouTube / Safari，子母畫面 (Picture in Picture) 會持續顯示即時逐字稿與翻譯。")
                .font(.system(size: 13))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var preview: some View {
        ZStack(alignment: .topTrailing) {
            // Inline preview of what PiP will show. The same
            // AVSampleBufferDisplayLayer is reused for PiP rendering.
            PiPPreview(layer: pip.displayLayer)
                .aspectRatio(16.0/9.0, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .overlay(
                    RoundedRectangle(cornerRadius: 12)
                        .strokeBorder(Color.secondary.opacity(0.25), lineWidth: 1)
                )

            if pip.isPiPActive {
                Label("PiP 進行中", systemImage: "pip.fill")
                    .font(.caption)
                    .padding(.horizontal, 8).padding(.vertical, 4)
                    .background(.ultraThinMaterial, in: Capsule())
                    .padding(8)
            }
        }
    }

    private var controls: some View {
        VStack(spacing: 12) {
            // Audio source selector — between picking up the mic (which
            // forces audio through the speaker) and tapping into the
            // system audio mix via the broadcast extension (lets the
            // user keep wearing earbuds).
            HStack {
                Text("音訊來源").font(.subheadline).foregroundColor(.secondary)
                Spacer()
                Picker("", selection: $audioSource) {
                    ForEach(AudioSource.allCases) { src in
                        Label(src.displayName, systemImage: src.systemImage).tag(src)
                    }
                }
                .pickerStyle(.segmented)
                .frame(maxWidth: 260)
                .disabled(isTranscribing)
            }

            // System-audio mode requires the user to tap a broadcast
            // button. The OS sheet lists every Broadcast Upload Extension
            // installed on the device — we set `preferredExtension` so
            // ours is selected by default. While broadcasting, iOS shows
            // a red status bar at the top of the screen.
            if audioSource == .systemAudio {
                HStack(spacing: 12) {
                    BroadcastPickerButton(
                        preferredExtension: broadcastExtensionBundleID
                    )
                    .frame(width: 56, height: 44)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("點擊左側按鈕開始 / 停止系統音訊廣播")
                            .font(.footnote)
                        Text("廣播啟動後，YouTube／Safari 等 App 的聲音會直接送進辨識管線；耳機可正常使用。")
                            .font(.caption2)
                            .foregroundColor(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer()
                }
            }

            HStack {
                Button {
                    if asr.status == .stop {
                        sessionStart = Date()
                        lastTranslation = ""
                        if audioSource == .systemAudio {
                            SystemAudioReader.presentSystemBroadcastPicker(
                                extensionBundleID: broadcastExtensionBundleID)
                        }
                        asr.start()
                    } else {
                        asr.stop()
                        if let s = sessionStart { saveActivity(start: s) }
                    }
                } label: {
                              Label(asr.status == .stop ? L10n.string("開始辨識") : L10n.string("停止辨識"),
                          systemImage: asr.status == .stop ? "mic.fill" : "stop.fill")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(!asr.isReady)

                Button {
                    if pip.isPiPActive { pip.stopPiP() } else { pip.startPiP() }
                } label: {
                              Label(pip.isPiPActive ? L10n.string("關閉懸浮") : L10n.string("啟動懸浮"),
                          systemImage: pip.isPiPActive ? "pip.exit" : "pip.enter")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .disabled(!pip.isPiPPossible || asr.status == .stop)
            }

            HStack {
                Toggle("啟用翻譯", isOn: $translationEnabled)
                    .toggleStyle(.switch)
                    .disabled(isTranscribing)
                Spacer()
                Picker("目標語言", selection: $targetLanguage) {
                    ForEach(TargetLanguage.allCases) { lang in
                        Text(lang.displayName).tag(lang)
                    }
                }
                .pickerStyle(.menu)
                .font(.system(size: 13))
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
                .layoutPriority(1)
                .disabled(!translationEnabled || isTranscribing)
            }
        }
    }

    private var footer: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let err = pip.lastError {
                Label(err, systemImage: "exclamationmark.triangle")
                    .font(.footnote).foregroundColor(.orange)
            }
            if let err = asr.errorMessage {
                Label(err, systemImage: "exclamationmark.triangle")
                    .font(.footnote).foregroundColor(.red)
            }
            if audioSource == .systemAudio, let err = sysReader.lastErrorMessage {
                Label(err, systemImage: "dot.radiowaves.left.and.right")
                    .font(.footnote).foregroundColor(.orange)
            }
            Text("提示：iOS 不允許 App 在其他 App 上層繪製浮動視窗，PiP 是唯一被官方支援的方式。\n• 「麥克風」模式：必須用揚聲器播放，麥克風才能拾取 YouTube／Safari 的聲音。\n• 「系統音訊」模式：透過廣播擴充元件直接擷取 App 播放的數位訊號，可繼續配戴耳機；廣播時頂端會出現紅色狀態列。")
                .font(.footnote)
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)

            if !pip.isSupported {
                Label("此裝置不支援 Picture in Picture。", systemImage: "xmark.octagon")
                    .font(.footnote)
                    .foregroundColor(.red)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: - Helpers

    private func resumePiPModeResources() {
        print("[FloatPiP] PiP mode appeared — resuming render/audio services")
        pip.startRendering()

        // System-audio reader is only needed while the PiP UI is visible.
        // It produces nothing until the user starts a broadcast, but its
        // 25 ms poll timer should not keep running after leaving this mode.
        sysReader.onSamples = { [weak asrSystem] samples in
            asrSystem?.feedExternalSamples(samples)
        }
        sysReader.start()
        updatePiPText(transcript: asr.subtitles, translation: lastTranslation)
    }

    private func suspendPiPModeResources() {
        print("[FloatPiP] PiP mode disappeared — suspending render/audio/ASR services")

        if asr.status == .recording, let start = sessionStart {
            saveActivity(start: start)
            sessionStart = nil
        }

        // Stop both recognizers because this feature owns both its mic and
        // system-audio ASR pipelines. Leaving the PiP mode should free CPU/GPU
        // for the rest of the app instead of continuing hidden transcription.
        asrMic.stop()
        asrSystem.stop()

        sysReader.onSamples = nil
        sysReader.stop()

        if pip.isPiPActive {
            pip.stopPiP()
        }
        pip.stopRendering()

        lastTranslation = ""
        detectedSource = .unknown
    }

    private func updatePiPText(transcript: String, translation: String) {
        let source = detectedSource == .unknown ? "" : detectedSource.displayName
        let target = translationEnabled ? targetLanguage.displayName : ""
        pip.setText(
            transcript: transcript,
            translation: translationEnabled ? translation : "",
            source: source,
            target: target
        )
    }

    private func saveActivity(start: Date) {
        let preview = String(asr.subtitles.prefix(120))
        guard !preview.isEmpty else { return }
        activityManager.add(ActivityItem(
            type: .realtimeTranscriptionAndTranslation,
              title: L10n.format("懸浮字幕 — %@", formatted(start)),
              subtitle: translationEnabled ? "→ \(targetLanguage.displayName)" : L10n.string("（無翻譯）"),
            createdAt: start,
            durationSeconds: Date().timeIntervalSince(start)))
    }

    private func formatted(_ date: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "MM/dd HH:mm"
        return f.string(from: date)
    }

    private func presentTimeLimitAlertIfNeeded(_ message: String?) {
        guard ASRUsagePolicy.isTimeLimitMessage(message) else { return }
        timeLimitAlertMessage = message
    }
}

// MARK: - UIView wrapper that hosts the AVSampleBufferDisplayLayer

private struct PiPPreview: UIViewRepresentable {
    let layer: AVSampleBufferDisplayLayer

    func makeUIView(context: Context) -> PiPHostView {
        let v = PiPHostView()
        v.attach(layer: layer)
        v.backgroundColor = .black
        return v
    }
    func updateUIView(_ uiView: PiPHostView, context: Context) {}
}

private final class PiPHostView: UIView {
    private weak var sampleLayer: AVSampleBufferDisplayLayer?

    func attach(layer: AVSampleBufferDisplayLayer) {
        if layer.superlayer !== self.layer {
            layer.removeFromSuperlayer()
            self.layer.addSublayer(layer)
        }
        self.sampleLayer = layer
        setNeedsLayout()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        sampleLayer?.frame = bounds
    }
}

// MARK: - Translation driver (iOS 18+) — drives Apple Translation and pipes
// the latest line back to the parent via callback.

private struct TranslationDriverIfAvailable: ViewModifier {
    let sentences: [String]
    let targetLanguage: TargetLanguage
    let enabled: Bool
    let onTranslation: (String, DetectedLanguage) -> Void

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *), enabled {
            #if canImport(Translation)
            content.modifier(TranslationDriver(
                sentences: sentences,
                targetLanguage: targetLanguage,
                onTranslation: onTranslation))
            #else
            content
            #endif
        } else {
            content
        }
    }
}

#if canImport(Translation)
@available(iOS 18.0, *)
private struct TranslationDriver: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase

    let sentences: [String]
    let targetLanguage: TargetLanguage
    let onTranslation: (String, DetectedLanguage) -> Void

    @State private var configuration: TranslationSession.Configuration?
    @State private var pending: [String] = []
    @State private var nextIndex: Int = 0
    @State private var lastSource: DetectedLanguage = .unknown
    @State private var translatedTail: [String] = []   // recent translated lines

    private var isApplicationActive: Bool {
        UIApplication.shared.applicationState == .active
    }

    func body(content: Content) -> some View {
        content
            .onAppear {
                print("[FloatPiP] TranslationDriver appear: sentences=\(sentences.count) pending=\(pending.count) translated=\(translatedTail.count) target=\(targetLanguage.displayName) scenePhase=\(scenePhase) appState=\(UIApplication.shared.applicationState.rawValue)")
                enqueueNew(from: sentences)
                refreshTranslationConfigurationIfActive()
            }
            .onChange(of: sentences) { newSentences in
                // [FloatPiP] If the upstream ASR cleared its buffer (Stop →
                // Start), `sentences.count` drops back to 0 (or shrinks).
                // We must reset our cursor; otherwise `nextIndex` stays at
                // the previous high-water mark and `enqueueNew` would
                // forever return early on the next session.
                print("[FloatPiP] TranslationDriver sentences changed: newCount=\(newSentences.count) capturedCount=\(sentences.count) nextIndex=\(nextIndex) pending=\(pending.count)")
                if newSentences.count < nextIndex {
                    print("[FloatPiP] TranslationDriver: sentences cleared "
                        + "(was \(nextIndex), now \(newSentences.count)) — resetting cursor")
                    nextIndex = 0
                    pending.removeAll()
                    translatedTail.removeAll()
                    onTranslation("", .unknown)
                }
                enqueueNew(from: newSentences)
            }
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                print("[FloatPiP] TranslationDriver app became active: sentences=\(sentences.count) pending=\(pending.count)")
                enqueueNew(from: sentences)
                refreshTranslationConfigurationIfActive()
            }
            .onChange(of: scenePhase) { phase in
                print("[FloatPiP] TranslationDriver scenePhase -> \(phase), appState=\(UIApplication.shared.applicationState.rawValue), pending=\(pending.count)")
                if isApplicationActive {
                    enqueueNew(from: sentences)
                    refreshTranslationConfigurationIfActive()
                } else {
                    configuration = nil
                }
            }
            .onChange(of: targetLanguage) { _ in
                print("[FloatPiP] TranslationDriver target changed -> \(targetLanguage.displayName); reset and replay sentences=\(sentences.count)")
                translatedTail.removeAll()
                pending.removeAll()
                nextIndex = 0
                onTranslation("", .unknown)
                enqueueNew(from: sentences)
            }
            .translationTask(configuration) { session in
                print("[FloatPiP] TranslationDriver translationTask fired: pending=\(pending.count) target=\(targetLanguage.displayName)")
                await runPending(session: session)
            }
    }

    private func enqueueNew(from sourceSentences: [String]) {
        guard nextIndex < sourceSentences.count else {
            print("[FloatPiP] TranslationDriver enqueue: no new finalized sentences; sourceCount=\(sourceSentences.count) capturedCount=\(sentences.count) nextIndex=\(nextIndex) pending=\(pending.count)")
            return
        }
        let new = Array(sourceSentences[nextIndex ..< sourceSentences.count])
        nextIndex = sourceSentences.count
        pending.append(contentsOf: new)
        print("[FloatPiP] TranslationDriver enqueue: added=\(new.count) pending=\(pending.count) last=\"\(preview(new.last ?? ""))\"")

        refreshTranslationConfigurationIfActive()
    }

    private func refreshTranslationConfigurationIfActive() {
        guard isApplicationActive else {
            print("[FloatPiP] TranslationDriver config skipped: app inactive; scenePhase=\(scenePhase) appState=\(UIApplication.shared.applicationState.rawValue) pending=\(pending.count)")
            configuration = nil
            return
        }
        guard let lastPending = pending.last else {
            print("[FloatPiP] TranslationDriver config skipped: no pending finalized sentence")
            return
        }

        let detected = LanguageDetector.detect(lastPending)
        print("[FloatPiP] TranslationDriver config: detected=\(detected.displayName) target=\(targetLanguage.displayName) pending=\(pending.count) text=\"\(preview(lastPending))\"")
        if detected != .unknown,
           let src = detected.appleLocale,
           detected.asTarget != targetLanguage {
            if detected != lastSource || configuration == nil {
                lastSource = detected
                print("[FloatPiP] TranslationDriver config: create source=\(detected.displayName) -> target=\(targetLanguage.displayName)")
                configuration = TranslationSession.Configuration(
                    source: src,
                    target: targetLanguage.appleLocale)
            } else {
                print("[FloatPiP] TranslationDriver config: invalidate existing source=\(detected.displayName) -> target=\(targetLanguage.displayName)")
                configuration?.invalidate()
            }
        } else if detected.asTarget == targetLanguage {
            // Source == target, pass-through
            print("[FloatPiP] TranslationDriver config: source equals target; pass-through pending=\(pending.count)")
            translatedTail.append(contentsOf: pending.map { targetLanguage.normalizedOutput($0) })
            trimTail()
            pending.removeAll()
            onTranslation(translatedTail.joined(separator: "\n"), detected)
        } else if detected == .unknown, configuration == nil {
            // Do not pass unknown-source text through to the translation line:
            // noisy English ASR often starts as "unknown" and would otherwise
            // appear as untranslated English under target 中文. Let Apple
            // Translation auto-detect the source instead.
            lastSource = .unknown
            print("[FloatPiP] TranslationDriver config: unknown source; create auto-source -> target=\(targetLanguage.displayName)")
            configuration = TranslationSession.Configuration(
                source: nil,
                target: targetLanguage.appleLocale)
        } else {
            print("[FloatPiP] TranslationDriver config: unknown source; invalidate existing config")
            configuration?.invalidate()
        }
    }

    private func runPending(session: TranslationSession) async {
        guard !pending.isEmpty else {
            print("[FloatPiP] TranslationDriver runPending: no pending text")
            return
        }
        let toTranslate = pending
        pending.removeAll()
        print("[FloatPiP] TranslationDriver runPending: batch=\(toTranslate.count) target=\(targetLanguage.displayName)")
        for (index, text) in toTranslate.enumerated() {
            let canRun = await MainActor.run {
                isApplicationActive
            }
            guard canRun else {
                let remaining = Array(toTranslate[index...])
                await MainActor.run {
                    print("[FloatPiP] TranslationDriver runPending: defer inactive remaining=\(remaining.count) scenePhase=\(scenePhase) appState=\(UIApplication.shared.applicationState.rawValue)")
                    pending.insert(contentsOf: remaining, at: 0)
                    configuration = nil
                }
                return
            }
            do {
                print("[FloatPiP] TranslationDriver request \(index + 1)/\(toTranslate.count): chars=\(text.count) text=\"\(preview(text))\"")
                let r = try await session.translate(text)
                await MainActor.run {
                    let translated = targetLanguage.normalizedOutput(r.targetText)
                    print("[FloatPiP] TranslationDriver output \(index + 1)/\(toTranslate.count): chars=\(translated.count) text=\"\(preview(translated))\"")
                    guard shouldDisplayTranslatedOutput(translated, sourceText: text) else {
                        print("[FloatPiP] TranslationDriver suppressed untranslated output for target=\(targetLanguage.displayName): text=\"\(preview(translated))\"")
                        return
                    }
                    translatedTail.append(translated)
                    trimTail()
                    onTranslation(translatedTail.joined(separator: "\n"), lastSource)
                }
            } catch {
                if Self.isBackgroundExecutionError(error) {
                    let remaining = Array(toTranslate[index...])
                    await MainActor.run {
                        print("[FloatPiP] TranslationDriver background/GPU error; retry remaining=\(remaining.count) error=\(error.localizedDescription)")
                        pending.insert(contentsOf: remaining, at: 0)
                        configuration = nil
                    }
                    return
                }
                await MainActor.run {
                    print("[FloatPiP] TranslationDriver failed: error=\(error.localizedDescription); suppress source fallback=\"\(preview(text))\"")
                    if translatedTail.isEmpty {
                        onTranslation("", lastSource)
                    }
                    trimTail()
                }
            }
        }
    }

    private func shouldDisplayTranslatedOutput(_ translated: String, sourceText: String) -> Bool {
        let output = translated.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !output.isEmpty else { return false }
        guard targetLanguage == .chinese else { return true }

        // If Chinese is the requested target, suppress obvious untranslated
        // English/Latin output. This keeps the PiP translation line from
        // showing source text when Apple Translation returns/pass-throughs a
        // noisy ASR sentence instead of zh-Hant text.
        if containsCJK(output) { return true }
        let source = sourceText.trimmingCharacters(in: .whitespacesAndNewlines)
        return !containsLatinLetter(source) || !containsLatinLetter(output)
    }

    private func containsCJK(_ text: String) -> Bool {
        text.unicodeScalars.contains { scalar in
            switch scalar.value {
            case 0x3040...0x30FF, 0x3400...0x4DBF, 0x4E00...0x9FFF, 0xAC00...0xD7AF:
                return true
            default:
                return false
            }
        }
    }

    private func containsLatinLetter(_ text: String) -> Bool {
        text.unicodeScalars.contains { scalar in
            (0x0041...0x005A).contains(scalar.value) || (0x0061...0x007A).contains(scalar.value)
        }
    }

    private static func isBackgroundExecutionError(_ error: Error) -> Bool {
        let message = String(describing: error).lowercased()
        return message.contains("backgroundexecutionnotpermitted")
            || message.contains("insufficient permission")
            || message.contains("submit gpu work from background")
    }

    private func preview(_ text: String, limit: Int = 80) -> String {
        let clean = text
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.count <= limit { return clean }
        return String(clean.prefix(limit)) + "…"
    }

    private func trimTail() {
        // Keep only last few lines so PiP frame stays readable.
        let maxLines = 6
        if translatedTail.count > maxLines {
            translatedTail.removeFirst(translatedTail.count - maxLines)
        }
    }
}
#endif

// MARK: - Broadcast picker button (system-audio capture)

/// SwiftUI wrapper around `RPSystemBroadcastPickerView`. The system-provided
/// view presents the OS broadcast sheet listing every Broadcast Upload
/// Extension on the device; tapping our extension's row starts capture.
/// Tapping it again while broadcasting brings up the stop confirmation.
private struct BroadcastPickerButton: UIViewRepresentable {
    let preferredExtension: String?

    func makeUIView(context: Context) -> RPSystemBroadcastPickerView {
        let v = RPSystemBroadcastPickerView(
            frame: .init(x: 0, y: 0, width: 56, height: 44))
        v.preferredExtension = preferredExtension
        v.showsMicrophoneButton = false
        // Recolor the inner UIButton image so it matches the app tint
        // (defaults to a small gray broadcast glyph).
        for sub in v.subviews {
            if let btn = sub as? UIButton {
                btn.imageView?.tintColor = .systemRed
            }
        }
        return v
    }

    func updateUIView(_ uiView: RPSystemBroadcastPickerView, context: Context) {
        uiView.preferredExtension = preferredExtension
    }
}
