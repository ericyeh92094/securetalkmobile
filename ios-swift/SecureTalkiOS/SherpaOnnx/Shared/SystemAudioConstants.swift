//
//  SystemAudioConstants.swift
//  SherpaOnnx (SecureTalk port)
//
//  Constants shared between the main app and the Broadcast Upload Extension.
//  Add this file to BOTH targets.
//

import Foundation

enum SystemAudioConstants {
    /// App-Group identifier. Must be enabled (with this exact value) on
    /// BOTH the main app target and the broadcast extension target via
    /// Signing & Capabilities → App Groups.
    static let appGroupIdentifier = "group.com.securetalk-ios.app"

    /// File name (inside the App-Group container) that backs the
    /// cross-process audio ring buffer.
    static let ringFileName = "system-audio-ring.bin"

    /// Sample rate the ring carries (mono Float32). The extension is
    /// responsible for resampling whatever AVFoundation hands it down to
    /// this rate before writing.
    static let ringSampleRate: Int = 16_000

    /// Number of Float32 samples the ring can hold. 4 s of headroom keeps
    /// us safely above any plausible main-app polling interval, while
    /// staying tiny (256 KB) compared to the 50 MB extension cap.
    static let ringCapacitySamples: Int = ringSampleRate * 4

    /// Bumped if the ring layout changes incompatibly.
    static let ringVersion: UInt32 = 1
    static let ringMagic: UInt32 = 0x53415552 // "SAUR" — System AUdio Ring

    /// Darwin notification posted by the extension when the audio session
    /// transitions (started / paused / finished) so the app side can
    /// react without polling.
    static let darwinNotificationStateChanged = "com.securetalk-ios.app.systemAudio.stateChanged"

    /// App-Group UserDefaults keys used for lightweight cross-process
    /// diagnostics. They let the main app distinguish "broadcast not
    /// started" from "broadcast started but no app audio is arriving" when
    /// the audio ring stays empty.
    static let statusActiveKey = "systemAudio.broadcast.active"
    static let statusUpdatedAtKey = "systemAudio.broadcast.updatedAt"
    static let statusAudioAppBuffersKey = "systemAudio.broadcast.audioAppBuffers"
    static let statusAudioMicBuffersKey = "systemAudio.broadcast.audioMicBuffers"
    static let statusDroppedBuffersKey = "systemAudio.broadcast.droppedBuffers"
    static let statusFramesWrittenKey = "systemAudio.broadcast.framesWritten"
}
