//
//  SystemAudioReader.swift
//  SherpaOnnx (SecureTalk port)
//
//  Polls the cross-process `SharedAudioRing` and forwards drained samples
//  to a callback. The Broadcast Upload Extension is the producer; this is
//  the consumer half — runs entirely inside the main app.
//
//  We use simple periodic polling instead of a kernel-level wakeup primitive
//  because:
//    1. The extension cannot signal a Mach port owned by the app (sandbox).
//    2. Darwin notifications work but coalesce events; relying on them for
//       per-buffer wakeups would add latency.
//    3. A 25 ms poll interval is cheap (mmap memcpy of <800 samples) and
//       within the latency budget of conversational ASR.
//

import Foundation
import ReplayKit
import UIKit
import os.log

private let log = OSLog(subsystem: "com.securetalk-ios.app",
                        category: "SystemAudioReader")

@MainActor
final class SystemAudioReader: ObservableObject {

    // MARK: - Public state

    enum Status { case stopped, broadcasting, error(String) }

    @Published private(set) var status: Status = .stopped
    @Published private(set) var lastErrorMessage: String?

    /// Receives newly-drained PCM samples (mono Float32 16 kHz). Set this
    /// before calling `start()`. Called on the polling queue, NOT main —
    /// callers must hop to the queue they want.
    var onSamples: (([Float]) -> Void)?

    // MARK: - Private state

    private var ring: SharedAudioRing?
    private var pollTimer: DispatchSourceTimer?
    private let pollQueue = DispatchQueue(
        label: "com.securetalk.system-audio-reader",
        qos: .userInteractive)

    /// Darwin-notification observer (extension publishes lifecycle events).
    private var darwinObserver: CFNotificationName?

    // MARK: - Public API

    func start() {
        guard pollTimer == nil else { return }
        lastErrorMessage = nil
        do {
            let ring = try SharedAudioRing.openOrCreate()
            self.ring = ring
            os_log("ring opened (capacity=%{public}d sr=%{public}d)",
                   log: log, type: .info, ring.capacity, ring.sampleRate)
            print("[FloatPiP] SystemAudioReader: ring opened (capacity=\(ring.capacity) sr=\(ring.sampleRate))")
        } catch {
            let msg = error.localizedDescription
            os_log("ring open FAILED: %{public}@", log: log, type: .error, msg)
            print("[FloatPiP] SystemAudioReader: ring open FAILED: \(msg)")
            status = .error(msg)
            lastErrorMessage = msg
            return
        }

        // Diagnostic counters captured by the timer closure (not @MainActor
        // so it can mutate from the polling queue).
        var lastLog = CFAbsoluteTimeGetCurrent()
        var ticks: Int = 0
        var ticksWithData: Int = 0
        var totalSamples: Int = 0

        let timer = DispatchSource.makeTimerSource(queue: pollQueue)
        timer.schedule(deadline: .now(), repeating: .milliseconds(25))
        timer.setEventHandler { [weak self] in
            guard let self = self else { return }
            guard let r = self.ring else { return }
            let samples = r.readAvailable()
            ticks += 1
            if !samples.isEmpty {
                ticksWithData += 1
                totalSamples += samples.count
                Task { @MainActor in
                    if self.lastErrorMessage != nil {
                        self.lastErrorMessage = nil
                    }
                }
                self.onSamples?(samples)
            }
            let now = CFAbsoluteTimeGetCurrent()
            if now - lastLog >= 2.0 {
                os_log("poll heartbeat: ticks=%{public}d withData=%{public}d samples=%{public}d (over %{public}.1fs)",
                       log: log, type: .info,
                       ticks, ticksWithData, totalSamples, now - lastLog)
                if totalSamples == 0, let diagnostic = Self.emptyRingDiagnosticMessage() {
                    print("[FloatPiP] SystemAudioReader: \(diagnostic)")
                    Task { @MainActor in
                        self.lastErrorMessage = diagnostic
                    }
                }
                lastLog = now
                ticks = 0
                ticksWithData = 0
                totalSamples = 0
            }
        }
        timer.resume()
        pollTimer = timer

        installDarwinObserver()
        os_log("polling started", log: log, type: .info)
        print("[FloatPiP] SystemAudioReader: polling started")
    }

    func stop() {
        pollTimer?.cancel()
        pollTimer = nil
        ring = nil
        removeDarwinObserver()
        status = .stopped
        print("[FloatPiP] SystemAudioReader: polling stopped")
    }

    /// Programmatically presents the system Broadcast Picker (a private-
    /// looking workaround used industry-wide: `RPSystemBroadcastPickerView`
    /// is a UIView containing a single button — we create one off-screen
    /// and synthesize a tap so the user only sees the OS sheet itself).
    /// Caller should also display a visible button as a fallback in case
    /// Apple eventually closes this hole.
    static func presentSystemBroadcastPicker(extensionBundleID: String) {
        let picker = RPSystemBroadcastPickerView(frame: .init(x: 0, y: 0, width: 60, height: 60))
        picker.preferredExtension = extensionBundleID
        picker.showsMicrophoneButton = false
        for sub in picker.subviews {
            if let btn = sub as? UIButton {
                btn.sendActions(for: .touchUpInside)
                return
            }
        }
    }

    private static func emptyRingDiagnosticMessage() -> String? {
        guard let defaults = UserDefaults(suiteName: SystemAudioConstants.appGroupIdentifier) else {
            return L10n.string("無法讀取系統音訊廣播狀態，請確認 App Group 設定。")
        }

        let active = defaults.bool(forKey: SystemAudioConstants.statusActiveKey)
        let updatedAt = defaults.double(forKey: SystemAudioConstants.statusUpdatedAtKey)
        let age = updatedAt > 0 ? Date().timeIntervalSince1970 - updatedAt : .infinity
        let audioAppBuffers = defaults.integer(forKey: SystemAudioConstants.statusAudioAppBuffersKey)
        let audioMicBuffers = defaults.integer(forKey: SystemAudioConstants.statusAudioMicBuffersKey)
        let framesWritten = defaults.integer(forKey: SystemAudioConstants.statusFramesWrittenKey)
        let dropped = defaults.integer(forKey: SystemAudioConstants.statusDroppedBuffersKey)

        guard active, age <= 5 else {
            return L10n.string("尚未收到系統音訊廣播。請點擊紅色廣播按鈕，並在系統視窗按「開始廣播」。")
        }
        if audioAppBuffers == 0 {
            if audioMicBuffers > 0 {
                return L10n.string("系統音訊廣播已啟動，但目前只收到麥克風音訊；請在其他 App 播放聲音，或確認廣播未開啟麥克風模式。")
            }
            return L10n.string("系統音訊廣播已啟動，但尚未收到 App 聲音；請開始播放 YouTube、Safari 或其他 App 的音訊。")
        }
        if framesWritten == 0 {
            return L10n.format("系統音訊廣播收到資料但尚未寫入音訊（已丟棄 %d 個緩衝）。請停止廣播後重試。", dropped)
        }
        return L10n.string("系統音訊正在等待新的聲音資料；請確認播放中的 App 仍有聲音。")
    }

    // MARK: - Darwin notification

    private func installDarwinObserver() {
        let name = SystemAudioConstants.darwinNotificationStateChanged as CFString
        darwinObserver = CFNotificationName(name)
        let context = Unmanaged.passUnretained(self).toOpaque()
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(),
            context,
            { _, observer, _, _, _ in
                guard let observer = observer else { return }
                let me = Unmanaged<SystemAudioReader>.fromOpaque(observer).takeUnretainedValue()
                Task { @MainActor in me.handleStateChanged() }
            },
            name, nil, .deliverImmediately)
    }

    private func removeDarwinObserver() {
        let context = Unmanaged.passUnretained(self).toOpaque()
        CFNotificationCenterRemoveEveryObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), context)
        darwinObserver = nil
    }

    private func handleStateChanged() {
        // The extension just transitioned (started or finished). We don't
        // know which directly, but we can infer: if our timer is running
        // and we recently saw samples → broadcasting; otherwise → stopped.
        // Update the published flag accordingly.
        if pollTimer != nil {
            status = .broadcasting
        } else {
            status = .stopped
        }
    }
}
