//
//  Components.swift
//  SherpaOnnx (SecureTalk port)
//
//  Shared UI components — adapted from SecureTalk macOS dashboard for iOS.
//

import Darwin
import Foundation
import SwiftUI

// MARK: - Action Card

struct ActionCard: View {
    let title: String
    let subtitle: String
    let systemImage: String
    let buttonTitle: String
    let actionSystemImage: String
    let isPrimary: Bool
    let action: () -> Void

    init(title: String,
         subtitle: String = "",
         systemImage: String,
         buttonTitle: String = "執行",
         actionSystemImage: String = "arrow.forward.circle.fill",
         isPrimary: Bool = false,
         action: @escaping () -> Void) {
        self.title = title
        self.subtitle = subtitle
        self.systemImage = systemImage
        self.buttonTitle = L10n.string(buttonTitle)
        self.actionSystemImage = actionSystemImage
        self.isPrimary = isPrimary
        self.action = action
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Image(systemName: systemImage)
                .font(.system(size: 28, weight: .regular))
                .foregroundColor(.accentColor)

            Text(title)
                .font(.system(size: 16, weight: .semibold))
                .foregroundColor(.primary)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)

            if !subtitle.isEmpty {
                Text(subtitle)
                    .font(.system(size: 13))
                    .foregroundColor(.secondary)
                    .lineLimit(3)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer(minLength: 4)

            Button(action: action) {
                SecureTalkIconButtonLabel(systemImage: actionSystemImage,
                                          accessibilityLabel: buttonTitle,
                                          minWidth: 44,
                                          height: 34)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(.blue)
        }
        .padding(16)
        .frame(maxWidth: .infinity, minHeight: 180, alignment: .topLeading)
        .background(
            RoundedRectangle(cornerRadius: 12)
                .fill(Color(.secondarySystemBackground))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 12)
                .stroke(Color(.separator).opacity(0.3), lineWidth: 0.5)
        )
    }
}

// MARK: - Compact Icon Controls

struct SecureTalkIconButtonLabel: View {
    let systemImage: String
    let accessibilityLabel: String
    var minWidth: CGFloat = 44
    var height: CGFloat = 36
    var fontSize: CGFloat = 16

    var body: some View {
        Image(systemName: systemImage)
            .font(.system(size: fontSize, weight: .semibold))
            .frame(minWidth: minWidth, minHeight: height)
            .accessibilityLabel(Text(L10n.string(accessibilityLabel)))
    }
}

struct SecureTalkStatusIcon: View {
    let message: String
    var tint: Color = .red

    private var systemImage: String {
        let lower = message.lowercased()
        if lower.contains("mic") || lower.contains("microphone") || message.contains("麥克風") {
            return "mic.slash.fill"
        }
        return "exclamationmark.triangle.fill"
    }

    var body: some View {
        Image(systemName: systemImage)
            .font(.system(size: 17, weight: .semibold))
            .foregroundColor(tint)
            .frame(width: 36, height: 30)
            .accessibilityLabel(Text(L10n.string(message)))
    }
}

// MARK: - Microphone Meter / Input Gain

struct MicrophoneLevelReading: Equatable {
    let rmsDBFS: Float
    let peakDBFS: Float
    let linearLevel: Float
    let isClipping: Bool

    static let silent = MicrophoneLevelReading(
        rmsDBFS: -120,
        peakDBFS: -120,
        linearLevel: 0,
        isClipping: false
    )
}

/// Thread-safe utility shared by realtime ASR and BiDi ASR capture paths.
/// It applies software input gain, clamps PCM to Float32 full-scale, and
/// returns a throttled level reading suitable for SwiftUI publication.
final class MicrophoneInputControl {
    static let minGainDB: Float = -12
    static let maxGainDB: Float = 18

    private let lock = NSLock()
    private var gainDB: Float = 0
    private var lastPublishedAt: CFAbsoluteTime = 0
    private let publishInterval: CFAbsoluteTime = 1.0 / 20.0

    var currentGainDB: Float {
        lock.lock()
        defer { lock.unlock() }
        return gainDB
    }

    @discardableResult
    func setGainDB(_ value: Float) -> Float {
        let clamped = min(Self.maxGainDB, max(Self.minGainDB, value))
        lock.lock()
        gainDB = clamped
        lock.unlock()
        return clamped
    }

    func resetMeterClock() {
        lock.lock()
        lastPublishedAt = 0
        lock.unlock()
    }

    func process(samples: [Float]) -> (samples: [Float], reading: MicrophoneLevelReading, shouldPublish: Bool) {
        guard !samples.isEmpty else { return (samples, .silent, true) }

        lock.lock()
        let localGainDB = gainDB
        let now = CFAbsoluteTimeGetCurrent()
        let shouldPublish = lastPublishedAt == 0 || now - lastPublishedAt >= publishInterval
        if shouldPublish { lastPublishedAt = now }
        lock.unlock()

        let gain = pow(10.0, Double(localGainDB) / 20.0)
        var adjusted = [Float]()
        adjusted.reserveCapacity(samples.count)

        var peak: Float = 0
        var sumSq: Double = 0
        var clipped = false

        for sample in samples {
            let scaled = Double(sample) * gain
            if scaled >= 1.0 {
                adjusted.append(1.0)
                clipped = true
            } else if scaled <= -1.0 {
                adjusted.append(-1.0)
                clipped = true
            } else {
                adjusted.append(Float(scaled))
            }

            let metered = adjusted[adjusted.count - 1]
            let absSample = abs(metered)
            if absSample > peak { peak = absSample }
            sumSq += Double(metered) * Double(metered)
            if absSample >= 0.999 { clipped = true }
        }

        let rms = sqrt(sumSq / Double(samples.count))
        let rmsDBFS = rms > 0 ? Float(20.0 * log10(rms)) : -120
        let peakDBFS = peak > 0 ? Float(20.0 * log10(Double(peak))) : -120
        let normalized = min(1, max(0, (rmsDBFS + 60) / 60))
        let reading = MicrophoneLevelReading(
            rmsDBFS: max(-120, rmsDBFS),
            peakDBFS: max(-120, peakDBFS),
            linearLevel: normalized,
            isClipping: clipped
        )

        return (adjusted, reading, shouldPublish)
    }
}

struct MicrophoneMeterGainControl: View {
    enum DisplayMode { case compact, expanded }

    let level: Float
    let rmsDBFS: Float
    let peakDBFS: Float
    let isClipping: Bool
    let gainDB: Float
    let isHardwareInputGainAvailable: Bool
    var isEnabled: Bool = true
    var mode: DisplayMode = .expanded
    let onGainChanged: (Float) -> Void

    var body: some View {
        switch mode {
        case .compact:
            compactBody
        case .expanded:
            expandedBody
        }
    }

    private var compactBody: some View {
        ViewThatFits(in: .horizontal) {
            compactMeter(showsDBText: true, meterWidth: 46)
            compactMeter(showsDBText: false, meterWidth: 36)
            Image(systemName: isClipping ? "exclamationmark.triangle.fill" : "mic.fill")
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(meterColor)
                .frame(width: 28, height: 24)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilitySummary)
    }

    private func compactMeter(showsDBText: Bool, meterWidth: CGFloat) -> some View {
        HStack(spacing: 6) {
            Image(systemName: isClipping ? "exclamationmark.triangle.fill" : "mic.fill")
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(meterColor)
            meterBar(width: meterWidth, height: 7)
            if showsDBText {
                Text(dbText)
                    .font(.system(size: 10, weight: .medium, design: .monospaced))
                    .foregroundColor(isClipping ? .red : .secondary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .frame(width: 48, alignment: .trailing)
            }
        }
    }

    private var expandedBody: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Label(L10n.string("麥克風"), systemImage: isClipping ? "exclamationmark.triangle.fill" : "mic.fill")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundColor(isClipping ? .red : .secondary)
                meterBar(width: nil, height: 9)
                Text(dbText)
                    .font(.system(size: 11, weight: .medium, design: .monospaced))
                    .foregroundColor(isClipping ? .red : .secondary)
                    .frame(width: 58, alignment: .trailing)
            }

            HStack(spacing: 10) {
                Text(L10n.string("增益"))
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(.secondary)
                Slider(
                    value: Binding(
                        get: { Double(gainDB) },
                        set: { onGainChanged(Float($0)) }
                    ),
                    in: Double(MicrophoneInputControl.minGainDB)...Double(MicrophoneInputControl.maxGainDB),
                    step: 1
                )
                .disabled(!isEnabled)
                Text(gainText)
                    .font(.system(size: 11, weight: .medium, design: .monospaced))
                    .foregroundColor(.secondary)
                    .frame(width: 52, alignment: .trailing)
            }

            if isClipping {
                Text(L10n.string("輸入過大，請降低麥克風增益。"))
                    .font(.system(size: 11, weight: .medium))
                    .foregroundColor(.red)
            } else if !isHardwareInputGainAvailable {
                Text(L10n.string("系統麥克風增益不可用；目前使用軟體增益。"))
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
            }
        }
        .padding(10)
        .background(Color(.tertiarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .accessibilityElement(children: .contain)
    }

    private func meterBar(width: CGFloat?, height: CGFloat) -> some View {
        GeometryReader { proxy in
            let fullWidth = width ?? proxy.size.width
            ZStack(alignment: .leading) {
                Capsule().fill(Color.secondary.opacity(0.18))
                Capsule()
                    .fill(meterColor)
                    .frame(width: max(2, fullWidth * CGFloat(min(1, max(0, level)))))
            }
        }
        .frame(width: width, height: height)
    }

    private var meterColor: Color {
        if isClipping || peakDBFS > -3 { return .red }
        if peakDBFS > -12 { return .orange }
        return .green
    }

    private var dbText: String {
        rmsDBFS <= -119 ? "-∞ dB" : String(format: "%.0f dB", rmsDBFS)
    }

    private var gainText: String {
        String(format: "%+.0f dB", gainDB)
    }

    private var accessibilitySummary: Text {
        Text(L10n.format("麥克風音量 %@，增益 %@", dbText, gainText))
    }
}

// MARK: - Activity Row

struct ActivityRow: View {
    let activity: ActivityItem

    private static let dateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateStyle = .medium
        f.timeStyle = .short
        return f
    }()

    private var durationLabel: String? {
        guard let duration = activity.durationSeconds, duration > 0 else { return nil }
        let minutes = Int(duration) / 60
        let seconds = Int(duration) % 60
        if minutes > 0 {
            return L10n.format("%lld分%lld秒", minutes, seconds)
        } else {
            return L10n.format("%lld秒", seconds)
        }
    }

    private var visibleSubtitle: String? {
        let subtitle = activity.subtitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !subtitle.isEmpty else { return nil }
        if Self.modelNameSubtitles.contains(subtitle.lowercased()) {
            return nil
        }
        return subtitle
    }

    private static let modelNameSubtitles: Set<String> = [
        "sensevoice small"
    ]

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: activity.type.systemImageName)
                .font(.system(size: 18))
                .foregroundColor(.accentColor)
                .frame(width: 28)

            VStack(alignment: .leading, spacing: 4) {
                Text(activity.title)
                    .font(.system(size: 15, weight: .medium))
                    .lineLimit(1)
                if let visibleSubtitle {
                    Text(visibleSubtitle)
                        .font(.system(size: 13))
                        .foregroundColor(.secondary)
                        .lineLimit(2)
                }
                HStack(spacing: 8) {
                    Text(activity.type.displayName)
                        .font(.system(size: 11, weight: .medium))
                        .padding(.horizontal, 6).padding(.vertical, 2)
                        .background(Color.accentColor.opacity(0.12))
                        .foregroundColor(.accentColor)
                        .clipShape(Capsule())
                    Text(Self.dateFormatter.string(from: activity.createdAt))
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                    if let durationLabel {
                        Text(durationLabel)
                            .font(.system(size: 11))
                            .foregroundColor(.secondary)
                    }
                }

                if !activity.generatedFiles.isEmpty {
                    generatedFiles
                        .padding(.top, 4)
                }
            }
            Spacer()
        }
        .padding(.vertical, 10)
        .padding(.horizontal, 16)
        .contentShape(Rectangle())
    }

    private var generatedFiles: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(activity.generatedFiles) { file in
                    if let url = file.url {
                        ShareLink(item: url) {
                            filePointerLabel(file)
                        }
                        .buttonStyle(.plain)
                        .foregroundColor(.accentColor)
                                    .accessibilityLabel(L10n.format("以文字編輯器開啟%@：%@", file.kind.displayName, file.fileName))
                    } else {
                        filePointerLabel(file)
                            .foregroundColor(.secondary)
                                      .accessibilityLabel(L10n.format("找不到檔案：%@", file.fileName))
                    }
                }
            }
        }
    }

    private func filePointerLabel(_ file: ActivityGeneratedFile) -> some View {
        Label(file.fileName, systemImage: file.kind.systemImageName)
            .font(.system(size: 11, weight: .medium))
            .lineLimit(1)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Color(.tertiarySystemBackground))
            .overlay(
                Capsule()
                    .stroke(Color(.separator), lineWidth: 0.5)
            )
            .clipShape(Capsule())
    }
}

// MARK: - Button Style (parity with SecureTalk's `.secureTalkButtonStyle`)

struct SecureTalkButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13, weight: .medium))
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(
                RoundedRectangle(cornerRadius: 6)
                    .fill(Color(.tertiarySystemBackground))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 6)
                    .stroke(Color(.separator), lineWidth: 0.5)
            )
            .opacity(configuration.isPressed ? 0.6 : 1.0)
    }
}

extension View {
    func secureTalkButtonStyle() -> some View {
        self.buttonStyle(SecureTalkButtonStyle())
    }
}

// MARK: - Section Header

struct SectionHeader: View {
    let title: String
    var trailing: AnyView? = nil

    var body: some View {
        HStack {
            Text(title).font(.system(size: 18, weight: .semibold))
            Spacer()
            trailing
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
    }
}
