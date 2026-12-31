//
//  ASRUsagePolicy.swift
//  SherpaOnnx (SecureTalk port — ios-swift target)
//
//  Central policy for SecureTalk-device-gated ASR limits.
//

import AVFoundation
import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// Detects whether a required SecureTalk USB microphone (MK-21) is currently
/// visible to AVAudioSession. The cached value is
/// refreshed on route changes and can also be refreshed synchronously before
/// starting ASR work.
final class MK21MicrophoneMonitor: NSObject {
    static let shared = MK21MicrophoneMonitor()
    static let statusDidChangeNotification = Notification.Name("MK21MicrophoneMonitor.statusDidChange")

    private let lock = NSLock()
    private var cachedAttached = false

    /// Serial queue for the background poll timer. Kept off the main
    /// queue because `refresh(prepareForInput: true)` toggles the
    /// AVAudioSession category and calls `setActive(_:)`, both of which
    /// can block briefly.
    private let pollQueue = DispatchQueue(
        label: "com.securetalk.MK21MicrophoneMonitor.poll",
        qos: .utility)
    private var pollTimer: DispatchSourceTimer?
    /// Poll cadence while the app is in the foreground. Short enough to
    /// feel real-time to the user (plug/unplug reflected within a couple
    /// of seconds), long enough that the momentary category-toggle inside
    /// `refresh(prepareForInput: true)` is not audible/intrusive.
    private let foregroundPollInterval: TimeInterval = 2.0
    /// Last time we emitted a full enumeration log. Poll calls with
    /// unchanged state suppress logging until this many seconds have
    /// elapsed since the previous verbose log, to keep the console
    /// readable.
    private var lastVerboseLogTimestamp: CFAbsoluteTime = 0
    private let verboseLogThrottleInterval: CFAbsoluteTime = 60.0

    var isMK21Attached: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cachedAttached
    }

    private override init() {
        super.init()
        // The very first refresh must switch the AVAudioSession into a
        // recording-capable category, otherwise `availableInputs` returns
        // nil under the default `.soloAmbient` category and USB Audio
        // Class devices (including MK-21) are invisible on cold launch.
        _ = refresh(context: "init", prepareForInput: true)
        let center = NotificationCenter.default
        center.addObserver(
            self,
            selector: #selector(handleAudioRouteChanged(_:)),
            name: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance()
        )
        center.addObserver(
            self,
            selector: #selector(handleAudioRouteChanged(_:)),
            name: AVAudioSession.mediaServicesWereResetNotification,
            object: AVAudioSession.sharedInstance()
        )
        #if canImport(UIKit)
        center.addObserver(
            self,
            selector: #selector(handleAppWillEnterForeground(_:)),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(handleAppDidBecomeActive(_:)),
            name: UIApplication.didBecomeActiveNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(handleAppDidEnterBackground(_:)),
            name: UIApplication.didEnterBackgroundNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(handleAppWillResignActive(_:)),
            name: UIApplication.willResignActiveNotification,
            object: nil
        )
        // Start polling immediately if the process is launched while
        // already active. `UIApplication.shared.applicationState` must
        // be read on the main thread.
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            if UIApplication.shared.applicationState == .active {
                self.startForegroundPolling()
            }
        }
        #endif
    }

    deinit {
        stopForegroundPolling()
        NotificationCenter.default.removeObserver(self)
    }

    @discardableResult
    func refresh(
        context: String = "refresh",
        prepareForInput: Bool = false,
        quiet: Bool = false
    ) -> Bool {
        let session = AVAudioSession.sharedInstance()

        let restoreAudioSession = prepareForInput
            ? Self.prepareSessionForInputEnumeration(session, context: context)
            : nil
        defer { restoreAudioSession?() }

        let currentRoute = session.currentRoute
        let availableInputs = session.availableInputs ?? []
        let attached = Self.routeContainsMK21(currentRoute)
            || Self.inputsContainMK21(availableInputs)

        // IMPORTANT: `AVAudioSession.availableInputs` only exposes USB
        // Audio Class devices while the active category is recording-
        // capable (`.record` / `.playAndRecord` / `.multiRoute`). Under
        // `.soloAmbient` / `.ambient` / `.playback` iOS reports only the
        // built-in mic — even when the USB mic is physically plugged in.
        //
        // If the caller did not ask us to `prepareForInput`, and the
        // current category is one of those non-recording categories, we
        // cannot make a negative determination: a `detected=false` here
        // just means "iOS won't tell us right now", not "the device was
        // unplugged". Retain the last-known-good cached value instead of
        // flipping to false, which was previously causing a false-negative
        // cascade: every `.categoryChange` route-change triggered a
        // refresh in the freshly-restored `.soloAmbient` category, that
        // refresh saw no USB, cached false, and posted a status-change
        // that the dashboard rendered as "device disconnected" — even
        // though the MK-21 was still physically attached.
        let canAuthoritativelyDetermine =
            prepareForInput || Self.categoryCanExposeInputs(session.category)
        if !canAuthoritativelyDetermine && !attached {
            if !quiet {
                Self.logEnumeration(
                    context: context + " (skip-downgrade)",
                    session: session,
                    preparedForInput: prepareForInput,
                    currentRoute: currentRoute,
                    availableInputs: availableInputs,
                    detected: attached
                )
            }
            lock.lock()
            let cached = cachedAttached
            lock.unlock()
            return cached
        }

        lock.lock()
        let oldValue = cachedAttached
        cachedAttached = attached
        lock.unlock()
        let stateChanged = (oldValue != attached)
        if stateChanged {
            NotificationCenter.default.post(
                name: Self.statusDidChangeNotification,
                object: self,
                userInfo: ["isAttached": attached]
            )
        }
        // Log full enumeration on: (a) any state change, (b) any non-
        // quiet caller, or (c) once every `verboseLogThrottleInterval`
        // seconds even for quiet callers so the console still has a
        // periodic heartbeat while polling.
        let now = CFAbsoluteTimeGetCurrent()
        let shouldLogVerbose = stateChanged || !quiet
            || (now - lastVerboseLogTimestamp) >= verboseLogThrottleInterval
        if shouldLogVerbose {
            lastVerboseLogTimestamp = now
            Self.logEnumeration(
                context: context,
                session: session,
                preparedForInput: prepareForInput,
                currentRoute: currentRoute,
                availableInputs: availableInputs,
                detected: attached
            )
        }
        return attached
    }

    // MARK: - Foreground polling

    /// Starts (or restarts) the periodic poll timer. iOS does not emit
    /// `AVAudioSession.routeChangeNotification` for USB Audio Class
    /// hot-plug events while the active session category is non-recording
    /// (e.g. the app is idle in `.soloAmbient`). Without a poll the
    /// monitor would miss both attach and detach events until the user
    /// initiates recording. The timer is only active while the app is
    /// in the foreground to avoid background CPU/battery cost and to
    /// avoid triggering an audio-session background-mode entitlement.
    private func startForegroundPolling() {
        pollQueue.async { [weak self] in
            guard let self = self else { return }
            self.pollTimer?.cancel()
            let timer = DispatchSource.makeTimerSource(queue: self.pollQueue)
            timer.schedule(
                deadline: .now() + self.foregroundPollInterval,
                repeating: self.foregroundPollInterval,
                leeway: .milliseconds(500)
            )
            timer.setEventHandler { [weak self] in
                guard let self = self else { return }
                _ = self.refresh(
                    context: "poll",
                    prepareForInput: true,
                    quiet: true
                )
            }
            timer.resume()
            self.pollTimer = timer
            print("[MK21] foreground polling started interval=\(self.foregroundPollInterval)s")
        }
    }

    private func stopForegroundPolling() {
        pollQueue.async { [weak self] in
            guard let self = self else { return }
            if self.pollTimer != nil {
                self.pollTimer?.cancel()
                self.pollTimer = nil
                print("[MK21] foreground polling stopped")
            }
        }
    }

    @objc private func handleAudioRouteChanged(_ notification: Notification) {
        let reason = Self.routeChangeReasonDescription(notification)
        // Route-change events fired as a side-effect of our own poll
        // cycle's category toggle (reason 8 = `.categoryChange`) would
        // otherwise print a full enumeration block every 2 seconds. Let
        // the throttled verbose-log heartbeat inside `refresh(quiet:)`
        // handle those. Meaningful reasons — a real USB attach/detach
        // (`.newDeviceAvailable` / `.oldDeviceUnavailable`), user
        // override, or a route-config change — are still logged in full.
        let quiet = reason.contains("route-change:\(AVAudioSession.RouteChangeReason.categoryChange.rawValue)")
        _ = refresh(context: reason, quiet: quiet)
    }

    #if canImport(UIKit)
    @objc private func handleAppWillEnterForeground(_ notification: Notification) {
        _ = refresh(context: "app-will-enter-foreground", prepareForInput: true)
        startForegroundPolling()
    }

    @objc private func handleAppDidBecomeActive(_ notification: Notification) {
        _ = refresh(context: "app-did-become-active", prepareForInput: true)
        startForegroundPolling()
    }

    @objc private func handleAppWillResignActive(_ notification: Notification) {
        stopForegroundPolling()
    }

    @objc private func handleAppDidEnterBackground(_ notification: Notification) {
        stopForegroundPolling()
    }
    #endif

    private static func routeContainsMK21(_ route: AVAudioSessionRouteDescription) -> Bool {
        route.inputs.contains(where: isMK21Input)
    }

    private static func inputsContainMK21(_ inputs: [AVAudioSessionPortDescription]) -> Bool {
        inputs.contains(where: isMK21Input)
    }

    private static func prepareSessionForInputEnumeration(
        _ session: AVAudioSession,
        context: String
    ) -> (() -> Void)? {
        let originalCategory = session.category
        let originalMode = session.mode
        let originalOptions = session.categoryOptions
        let shouldRestoreCategory = !categoryCanExposeInputs(originalCategory)

        do {
            if shouldRestoreCategory {
                try session.setCategory(
                    .playAndRecord,
                    mode: .measurement,
                    options: inputEnumerationOptions()
                )
            }
            try session.setActive(true, options: .notifyOthersOnDeactivation)
        } catch {
            print("[MK21] input enumeration prepare failed context=\(context) "
                + "category=\(session.category.rawValue) mode=\(session.mode.rawValue) "
                + "error=\(error.localizedDescription)")
            return nil
        }

        guard shouldRestoreCategory else { return nil }
        return {
            do {
                try session.setActive(false, options: .notifyOthersOnDeactivation)
                try session.setCategory(
                    originalCategory,
                    mode: originalMode,
                    options: originalOptions
                )
            } catch {
                print("[MK21] input enumeration restore failed context=\(context) "
                    + "targetCategory=\(originalCategory.rawValue) "
                    + "targetMode=\(originalMode.rawValue) "
                    + "error=\(error.localizedDescription)")
            }
        }
    }

    private static func categoryCanExposeInputs(_ category: AVAudioSession.Category) -> Bool {
        category == .record || category == .playAndRecord || category == .multiRoute
    }

    private static func inputEnumerationOptions() -> AVAudioSession.CategoryOptions {
        var options: AVAudioSession.CategoryOptions = [
            .defaultToSpeaker,
            .mixWithOthers,
        ]
        if #available(iOS 14.5, *) {
            options.insert(.allowBluetoothA2DP)
        }
        options.insert(.allowBluetoothHFP)
        return options
    }

    private static func isMK21Input(_ input: AVAudioSessionPortDescription) -> Bool {
        guard supportedDeviceNameMatches(input.portName) else { return false }

        // iOS usually reports USB microphones as `.usbAudio`. Keep the rawValue
        // fallback for vendor-specific route strings while still requiring the
        // supported SecureTalk product name match above.
        return input.portType == .usbAudio
            || input.portType.rawValue.localizedCaseInsensitiveContains("usb")
    }

    private static func isUSBInput(_ input: AVAudioSessionPortDescription) -> Bool {
        input.portType == .usbAudio
            || input.portType.rawValue.localizedCaseInsensitiveContains("usb")
    }

    private static func logEnumeration(
        context: String,
        session: AVAudioSession,
        preparedForInput: Bool,
        currentRoute: AVAudioSessionRouteDescription,
        availableInputs: [AVAudioSessionPortDescription],
        detected: Bool
    ) {
        let outputs = currentRoute.outputs
            .map { "\($0.portType.rawValue)(\($0.portName))" }
            .joined(separator: ",")
        print("[MK21] USB mic enumeration context=\(context) "
            + "preparedForInput=\(preparedForInput) "
            + "detected=\(detected) category=\(session.category.rawValue) "
            + "mode=\(session.mode.rawValue) sampleRate=\(session.sampleRate) "
            + "currentInputs=\(currentRoute.inputs.count) "
            + "availableInputs=\(availableInputs.count) "
            + "outputs=\(outputs)")

        if currentRoute.inputs.isEmpty {
            print("[MK21] currentRoute.inputs: none")
        } else {
            for (index, input) in currentRoute.inputs.enumerated() {
                print("[MK21] currentRoute.inputs[\(index)] \(inputLogDescription(input))")
            }
        }

        if availableInputs.isEmpty {
            print("[MK21] availableInputs: none")
        } else {
            for (index, input) in availableInputs.enumerated() {
                print("[MK21] availableInputs[\(index)] \(inputLogDescription(input))")
            }
        }
    }

    private static func inputLogDescription(_ input: AVAudioSessionPortDescription) -> String {
        let normalizedName = normalizedDeviceName(input.portName)
        let nameMatchesMK21 = normalizedName.contains("mk21")
        let nameMatchesSecureTalkMic = normalizedName.contains("securetalkmic")
        let nameMatchesSupportedDevice = supportedDeviceNameMatches(input.portName)
        let usb = isUSBInput(input)
        let supportedSecureTalkMic = isMK21Input(input)
        let channels = input.channels?.map { channel in
            "#\(channel.channelNumber):\(channel.channelName)"
        }.joined(separator: ",") ?? "none"
        let dataSources = input.dataSources?.map { source in
            "\(source.dataSourceName)#\(source.dataSourceID)"
        }.joined(separator: ",") ?? "none"
        let selectedDataSource = input.selectedDataSource.map {
            "\($0.dataSourceName)#\($0.dataSourceID)"
        } ?? "none"

        return "name=\"\(input.portName)\" normalized=\"\(normalizedName)\" "
            + "type=\(input.portType.rawValue) uid=\(input.uid) "
            + "isUSB=\(usb) nameMatchesMK21=\(nameMatchesMK21) "
            + "nameMatchesSecureTalkMic=\(nameMatchesSecureTalkMic) "
            + "nameMatchesSupportedDevice=\(nameMatchesSupportedDevice) "
            + "isMK21=\(supportedSecureTalkMic) "
            + "isSupportedSecureTalkMic=\(supportedSecureTalkMic) channels=[\(channels)] "
            + "dataSources=[\(dataSources)] selectedDataSource=\(selectedDataSource)"
    }

    private static func routeChangeReasonDescription(_ notification: Notification) -> String {
        guard notification.name == AVAudioSession.routeChangeNotification else {
            return notification.name.rawValue
        }
        guard let raw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: raw) else {
            return "route-change:unknown"
        }
        return "route-change:\(reason.rawValue)"
    }

    private static func normalizedDeviceName(_ name: String) -> String {
        name.lowercased()
            .replacingOccurrences(of: "-", with: "")
            .replacingOccurrences(of: "_", with: "")
            .replacingOccurrences(of: " ", with: "")
    }

    private static func supportedDeviceNameMatches(_ name: String) -> Bool {
        let normalizedName = normalizedDeviceName(name)
        // Accept both the model-code product string ("MK-21", "MK 21", ...)
        // and the marketing product string ("SecureTalk Mic", ...). Some
        // USB descriptors take an extra beat on cold plug-in before the
        // full product string is read; during that window the port may
        // report the marketing name instead of the model code, so we
        // must accept both to avoid a false negative on initial launch.
        return normalizedName.contains("mk21")
            || normalizedName.contains("securetalkmic")
    }
}

enum ASRUsagePolicy {
    static let offlineLimitSeconds: Double = 60.0
    static let realtimeLimitSeconds: Double = 60.0
    static let asrSampleRate: Double = 16_000.0

    static var offlineLimitSamples: Int {
        Int(offlineLimitSeconds * asrSampleRate)
    }

    static var realtimeLimitSamples: Int64 {
        Int64(realtimeLimitSeconds * asrSampleRate)
    }

    static var secureTalkDeviceRequiredMessage: String {
        L10n.string("請連接 USB 麥克風「SecureTalk 裝置」以繼續辨識")
    }

    static var timeLimitAlertTitle: String {
        L10n.string("辨識時間已達上限")
    }

    static var offlineLimitMessage: String {
        secureTalkDeviceRequiredMessage
    }

    static var realtimeLimitMessage: String {
        secureTalkDeviceRequiredMessage
    }

    static func exceedsOfflineLimit(sampleCount: Int) -> Bool {
        sampleCount > offlineLimitSamples
    }

    static func exceedsRealtimeLimit(sampleCount: Int64) -> Bool {
        sampleCount >= realtimeLimitSamples
    }


    static func isTimeLimitMessage(_ message: String?) -> Bool {
        message == offlineLimitMessage || message == realtimeLimitMessage
    }
}
