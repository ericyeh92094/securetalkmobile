//
//  RealtimeASRFeatureView.swift
//  SherpaOnnx (SecureTalk port — ios-swift target)
//
//  Wraps SenseVoiceStreamingViewModel with a SecureTalk-style UI.
//

import SwiftUI

struct RealtimeASRFeatureView: View {
    @StateObject private var vm = SenseVoiceStreamingViewModel()
    @EnvironmentObject var activityManager: ActivityManager
    @EnvironmentObject var appSettings: AppSettings
    @Environment(\.horizontalSizeClass) private var hSize

    @State private var sessionStart: Date?
    @State private var pulse = false
    @State private var timeLimitAlertMessage: String?
    @State private var showMicAdjustment = false

    private var usesCompactLayout: Bool { hSize == .compact }

    var body: some View {
        VStack(spacing: 0) {
            statusBar
            Divider()
            transcriptArea
            if let err = vm.errorMessage {
                SecureTalkStatusIcon(message: err)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.red.opacity(0.08))
            }
            Divider()
            controlBar
        }
        .background(Color(.systemBackground))
        .onChange(of: vm.status) { newValue in
            switch newValue {
            case .recording:
                sessionStart = Date()
            case .stop:
                if let start = sessionStart {
                    saveActivity(start: start)
                    sessionStart = nil
                }
            }
        }
        .onChange(of: vm.errorMessage) { message in
            presentTimeLimitAlertIfNeeded(message)
        }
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

    // MARK: - UI

    private var statusBar: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                recordingStatus

                Spacer(minLength: 8)

                if !usesCompactLayout {
                    micIndicatorButton
                }

                Image(systemName: "cpu")
                    .font(.caption)
                    .foregroundColor(.secondary)
                    .accessibilityLabel("本機語音辨識")
            }

            if usesCompactLayout {
                HStack {
                    Spacer(minLength: 0)
                    micIndicatorButton
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Color(.secondarySystemBackground))
    }

    private var recordingStatus: some View {
        HStack(spacing: 8) {
            Circle()
                .fill(vm.status == .recording ? Color.red : Color.secondary)
                .frame(width: 10, height: 10)
                .scaleEffect(pulse && vm.status == .recording ? 1.4 : 1.0)
                .animation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true),
                           value: pulse)
                .onAppear { pulse = true }

            if !vm.isReady {
                ProgressView().controlSize(.small)
                Text("正在載入辨識器…")
                    .font(.system(size: 14, weight: .medium))
            } else {
                Text(vm.status == .recording ? L10n.string("錄音中…") : L10n.string("待機"))
                    .font(.system(size: 14, weight: .medium))
            }
        }
        .lineLimit(1)
        .minimumScaleFactor(0.85)
    }

    private var micIndicatorButton: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.2)) {
                showMicAdjustment.toggle()
            }
        } label: {
            MicrophoneMeterGainControl(
                level: vm.micLevel,
                rmsDBFS: vm.micRmsDBFS,
                peakDBFS: vm.micPeakDBFS,
                isClipping: vm.isMicClipping,
                gainDB: vm.inputGainDB,
                isHardwareInputGainAvailable: vm.isHardwareInputGainAvailable,
                mode: .compact,
                onGainChanged: vm.setInputGainDB
            )
        }
        .buttonStyle(.plain)
        .accessibilityLabel(showMicAdjustment ? "隱藏麥克風調整" : "顯示麥克風調整")
    }

    private var transcriptArea: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    if vm.subtitles.isEmpty {
                        VStack(spacing: 6) {
                            Image(systemName: "waveform")
                                .font(.system(size: 36))
                                .foregroundColor(.secondary)
                            Text("按下「開始」後即時辨識結果會顯示在此處。")
                                .font(.system(size: 14))
                                .foregroundColor(.secondary)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.top, 60)
                    } else {
                        Text(vm.subtitles)
                            .font(.system(size: 16))
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .id("transcript")
                    }
                }
                .padding(16)
            }
            .onChange(of: vm.subtitles) { _ in
                withAnimation { proxy.scrollTo("transcript", anchor: .bottom) }
            }
        }
    }

    private var controlBar: some View {
        VStack(spacing: 12) {
            if showMicAdjustment {
                MicrophoneMeterGainControl(
                    level: vm.micLevel,
                    rmsDBFS: vm.micRmsDBFS,
                    peakDBFS: vm.micPeakDBFS,
                    isClipping: vm.isMicClipping,
                    gainDB: vm.inputGainDB,
                    isHardwareInputGainAvailable: vm.isHardwareInputGainAvailable,
                    isEnabled: vm.isReady,
                    mode: .expanded,
                    onGainChanged: vm.setInputGainDB
                )
                .transition(.opacity.combined(with: .move(edge: .bottom)))
            }

            HStack(spacing: 12) {
                Button {
                    vm.toggleRecorder()
                } label: {
                    SecureTalkIconButtonLabel(systemImage: vm.status == .recording ? "stop.circle.fill" : "mic.circle.fill",
                                              accessibilityLabel: vm.status == .recording ? "停止" : "開始",
                                              height: 40,
                                              fontSize: 18)
                        .font(.system(size: 16, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                }
                .buttonStyle(.borderedProminent)
                .tint(vm.status == .recording ? .red : .accentColor)
                .disabled(!vm.isReady && vm.status == .stop)

                if !vm.subtitles.isEmpty {
                    Button {
                        UIPasteboard.general.string = vm.subtitles
                    } label: {
                        Image(systemName: "doc.on.doc")
                            .padding(.vertical, 10)
                            .frame(width: 44)
                    }
                    .buttonStyle(.bordered)
                    .accessibilityLabel("複製逐字稿")
                }
            }
        }
        .padding(16)
    }

    // MARK: -

    private func saveActivity(start: Date) {
        let preview = String(vm.subtitles.prefix(120))
        guard !preview.isEmpty else { return }
        let item = ActivityItem(
            type: .realtimeTranscriptionAndTranslation,
              title: L10n.format("即時辨識 — %@", formatted(start)),
            createdAt: start,
            durationSeconds: Date().timeIntervalSince(start)
        )
        activityManager.add(item)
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
