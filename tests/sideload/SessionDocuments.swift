// SPDX-License-Identifier: GPL-3.0-or-later
// Only compiled into the disposable developer fixture. Exercise the real
// Foundation coordinator, audio file reader and Files UI on an app-owned
// folder. No iCloud container, selected file, recording or network is needed.
import AVFoundation
import Foundation
import UIKit
import UniformTypeIdentifiers

private let tracks = 16
private let samples: AVAudioFrameCount = 4800

private func writeTrack(_ url: URL, _ track: Int) throws {
    guard let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2),
          let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: samples),
          let channels = buffer.floatChannelData else { throw CocoaError(.fileWriteUnknown) }
    buffer.frameLength = samples
    // A short, different impulse position in each file catches swapped
    // tracks, swapped channels and incomplete files. Nothing is played.
    for side in 0..<2 {
        channels[side].update(repeating: 0, count: Int(samples))
        channels[side][track * 17 + side] = side == 0 ? 0.5 : -0.25
    }
    let file = try AVAudioFile(forWriting: url, settings: format.settings)
    try file.write(from: buffer)
}

private func writeSession(_ folder: URL) throws {
    let files = FileManager.default
    let audio = folder.appendingPathComponent("Audio Files", isDirectory: true)
    try files.createDirectory(at: audio, withIntermediateDirectories: true)
    for n in 1...tracks {
        try writeTrack(audio.appendingPathComponent("Track \(n).caf"), n)
    }
    let index = folder.appendingPathComponent("Session.plist")
    let bytes = try PropertyListEncoder().encode(Array(1...tracks))
    try bytes.write(to: index, options: .atomic)
}

private func readSession(_ folder: URL) throws -> Bool {
    let index = try Data(contentsOf: folder.appendingPathComponent("Session.plist"))
    let order = try PropertyListDecoder().decode([Int].self, from: index)
    guard order == Array(1...tracks) else { return false }
    let audio = folder.appendingPathComponent("Audio Files", isDirectory: true)
    let files = try FileManager.default.contentsOfDirectory(at: audio,
        includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey], options: [.skipsHiddenFiles])
    guard files.count == tracks else { return false }
    for n in order {
        let file = try AVAudioFile(forReading: audio.appendingPathComponent("Track \(n).caf"))
        guard file.length == AVAudioFramePosition(samples), file.processingFormat.channelCount == 2,
              file.processingFormat.sampleRate == 48000,
              let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: samples)
              else { return false }
        try file.read(into: buffer)
        guard buffer.frameLength == samples, let channels = buffer.floatChannelData,
              channels[0][n * 17] == 0.5, channels[1][n * 17 + 1] == -0.25 else { return false }
    }
    return true
}

private func coordinateSession(_ folder: URL, firstLaunch: Bool) {
    let coordinator = NSFileCoordinator(filePresenter: nil)
    var problem: NSError?
    if firstLaunch {
        var written = false
        coordinator.coordinate(writingItemAt: folder, options: [], error: &problem) { url in
            do {
                try writeSession(url)
                written = true
            } catch { written = false }
        }
        sessionResult("written", [problem == nil && written])
        if problem != nil || !written { return }
    }
    var readable = false
    let start = DispatchTime.now().uptimeNanoseconds
    coordinator.coordinate(readingItemAt: folder, options: .withoutChanges, error: &problem) { url in
        readable = (try? readSession(url)) == true
    }
    let fast = DispatchTime.now().uptimeNanoseconds - start < 5_000_000_000
    sessionResult(firstLaunch ? "read" : "reread", [problem == nil && readable, fast])
}

@MainActor
private func showFiles(_ folder: URL, firstLaunch: Bool) async {
    // The host can observe a foreground PID before the SwiftUI scene is
    // active. Wait for the app's own key window, without dismissing a
    // sheet that may be protecting a system prompt.
    var presenter: (UIWindow, UIViewController)?
    for attempt in 0...40 {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first(where: { $0.activationState == .foregroundActive })
        let window = scene?.windows.first(where: { $0.isKeyWindow })
        let view = window?.rootViewController
        if let window, let view, view.presentedViewController == nil, view.viewIfLoaded?.window === window {
            presenter = (window, view)
            break
        }
        if attempt == 40 {
            sessionResult(firstLaunch ? "picker-presenter" : "browser-presenter",
                          [scene != nil, window != nil, view != nil, view?.presentedViewController == nil])
            break
        }
        try? await Task.sleep(nanoseconds: 100_000_000)
    }
    guard let (window, view) = presenter else {
        sessionResult(firstLaunch ? "picker" : "browser", [false])
        return
    }
    let audio = folder.appendingPathComponent("Audio Files", isDirectory: true)
    if !firstLaunch {
        // FileProvider must resolve the existing location after a full boot.
        // UIKit expects this controller at the root. Do not accept a copy
        // imported into another folder or inspect any user-selected URL.
        let browser = UIDocumentBrowserViewController(forOpening: [.audio])
        browser.allowsDocumentCreation = false
        browser.allowsPickingMultipleItems = false
        let track = audio.appendingPathComponent("Track 1.caf")
        window.rootViewController = browser
        // A single main-queue turn need not complete a window transition.
        for _ in 0..<30 {
            if browser.viewIfLoaded?.window === window || window.rootViewController !== browser { break }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        let visible = window.rootViewController === browser && browser.viewIfLoaded?.window === window
        sessionResult("browser", [visible])
        guard visible else { return }
        browser.revealDocument(at: track, importIfNeeded: false) { url, error in
            let success = error == nil && url?.isFileURL == true
            let same = success && url?.resolvingSymlinksInPath().standardizedFileURL ==
                track.resolvingSymlinksInPath().standardizedFileURL
            sessionResult("revealed", [success, same])
        }
        return
    }
    let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.audio], asCopy: false)
    picker.directoryURL = audio
    picker.modalPresentationStyle = .fullScreen
    view.present(picker, animated: false) { sessionResult("picker", [true]) }
}

func exerciseDocuments(firstLaunch: Bool) {
    guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
    let folder = docs.appendingPathComponent("Studio Session", isDirectory: true)
    Task.detached { coordinateSession(folder, firstLaunch: firstLaunch) }
    // Do not cover the SwiftUI view during the launch, camera and Metal
    // checks. The host requests the picker once those checks have returned.
    Task.detached {
        let trigger = docs.appendingPathComponent(firstLaunch ? "DevProbe-open" : "DevProbe-browse")
        for _ in 0..<240 {
            if FileManager.default.fileExists(atPath: trigger.path) {
                try? FileManager.default.removeItem(at: trigger)
                await showFiles(folder, firstLaunch: firstLaunch)
                return
            }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
    }
}
