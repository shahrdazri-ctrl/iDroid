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
// Spread impulses across render blocks, away from their boundaries.
private let spacing = 277

private func writeTrack(_ url: URL, _ track: Int) throws {
    guard let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2),
          let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: samples),
          let channels = buffer.floatChannelData else { throw CocoaError(.fileWriteUnknown) }
    buffer.frameLength = samples
    // A short, different impulse position in each file catches swapped
    // tracks, swapped channels and incomplete files. Nothing is played.
    for side in 0..<2 {
        channels[side].update(repeating: 0, count: Int(samples))
        channels[side][track * spacing + side] = side == 0 ? 0.5 : -0.25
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

private func readSession(_ folder: URL) throws -> [AVAudioPCMBuffer]? {
    let index = try Data(contentsOf: folder.appendingPathComponent("Session.plist"))
    let order = try PropertyListDecoder().decode([Int].self, from: index)
    guard order == Array(1...tracks) else { return nil }
    let audio = folder.appendingPathComponent("Audio Files", isDirectory: true)
    let files = try FileManager.default.contentsOfDirectory(at: audio,
        includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey], options: [.skipsHiddenFiles])
    guard files.count == tracks else { return nil }
    var buffers: [AVAudioPCMBuffer] = []
    for n in order {
        let file = try AVAudioFile(forReading: audio.appendingPathComponent("Track \(n).caf"))
        guard file.length == AVAudioFramePosition(samples), file.processingFormat.channelCount == 2,
              file.processingFormat.sampleRate == 48000,
              let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: samples)
              else { return nil }
        try file.read(into: buffer)
        guard buffer.frameLength == samples, let channels = buffer.floatChannelData,
              channels[0][n * spacing] == 0.5, channels[1][n * spacing + 1] == -0.25 else { return nil }
        buffers.append(buffer)
    }
    return buffers
}

private enum RenderError: Error { case incomplete, invalidOutput }

private func renderBlocks(_ engine: AVAudioEngine, _ block: AVAudioPCMBuffer,
                          frames: AVAudioFrameCount, receive: (AVAudioPCMBuffer) throws -> Void) throws {
    var remaining = frames
    var retries = 0
    while remaining > 0 {
        let count = min(block.frameCapacity, remaining)
        guard count > 0 else { throw RenderError.incomplete }
        let status = try engine.renderOffline(count, to: block)
        if status == .cannotDoInCurrentContext && retries < 8 {
            retries += 1
            continue
        }
        guard status == .success, block.frameLength == count else { throw RenderError.incomplete }
        try receive(block)
        remaining -= count
    }
}

// Render the app's own fixture without requesting any audio input or
// playing a sound. A second pass after boot changes both faders and the
// render quantum. Validate every exported sample, including silent regions.
private func mixSession(_ buffers: [AVAudioPCMBuffer], firstLaunch: Bool) {
    let output = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".caf")
    let engine = AVAudioEngine()
    var stages = [false, false, false]
    defer {
        engine.stop()
        try? FileManager.default.removeItem(at: output)
        sessionResult(firstLaunch ? "mix" : "remix", stages)
    }
    let quantum: AVAudioFrameCount = firstLaunch ? 256 : 1024
    guard buffers.count == tracks,
          let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2),
          let block = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: quantum) else { return }
    var players: [AVAudioPlayerNode] = []
    let mixer = engine.mainMixerNode
    for (index, track) in buffers.enumerated() {
        let node = AVAudioPlayerNode()
        engine.attach(node)
        engine.connect(node, to: mixer, fromBus: 0, toBus: AVAudioNodeBus(index), format: format)
        node.volume = firstLaunch || index.isMultiple(of: 2) ? 1 : 0.5
        node.scheduleBuffer(track, completionHandler: nil)
        players.append(node)
    }
    do {
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: quantum)
        try engine.start()
        for node in players { node.play() }
        stages[0] = true
        do {
            let file = try AVAudioFile(forWriting: output, settings: format.settings)
            try renderBlocks(engine, block, frames: samples) { try file.write(from: $0) }
        }
        stages[1] = true
        let file = try AVAudioFile(forReading: output)
        guard file.length == AVAudioFramePosition(samples), file.processingFormat.channelCount == 2,
              file.processingFormat.sampleRate == 48000,
              let mix = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: samples) else { return }
        try file.read(into: mix)
        guard mix.frameLength == samples, let data = mix.floatChannelData else { return }
        for i in 0..<Int(samples) {
            let n = i / spacing
            let gain: Float = firstLaunch || !n.isMultiple(of: 2) ? 1 : 0.5
            for side in 0..<2 {
                let impulse = (1...tracks).contains(n) && i == n * spacing + side
                let expected: Float = impulse ? gain * (side == 0 ? 0.5 : -0.25) : 0
                guard abs(data[side][i] - expected) < 0.0001 else { return }
            }
        }
        stages[2] = true
    } catch {
        // Report the last completed stage only. No file paths leave the guest.
    }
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
    var buffers: [AVAudioPCMBuffer]?
    let start = DispatchTime.now().uptimeNanoseconds
    coordinator.coordinate(readingItemAt: folder, options: .withoutChanges, error: &problem) { url in
        buffers = try? readSession(url)
    }
    let fast = DispatchTime.now().uptimeNanoseconds - start < 5_000_000_000
    sessionResult(firstLaunch ? "read" : "reread", [problem == nil && buffers != nil, fast])
    if problem == nil, let buffers {
        mixSession(buffers, firstLaunch: firstLaunch)
    }
}

// A reveal callback alone doesn't prove that UIKit can coordinate and
// open a file after boot. Validate the fixture in UIDocument's own read
// path, independently of AVAudioFile and without ever editing a document.
private final class SessionTrack: UIDocument {
    private var loaded = false

    override func load(fromContents contents: Any, ofType typeName: String?) throws {
        guard let data = contents as? Data, data.starts(with: "caff".utf8),
              data.count >= Int(samples) * 2 * MemoryLayout<Float>.size else {
            throw CocoaError(.fileReadCorruptFile)
        }
        loaded = true
    }

    func checkRead() {
        open { success in
            guard success else {
                sessionResult("track", [false, false, false])
                return
            }
            let valid = self.loaded
            self.close { closed in sessionResult("track", [true, valid, closed]) }
        }
    }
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
            if window.rootViewController !== browser { break }
            if browser.viewIfLoaded?.window === window && browser.transitionCoordinator == nil &&
                window.windowScene?.activationState == .foregroundActive && window.isKeyWindow { break }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        let visible = window.rootViewController === browser && browser.viewIfLoaded?.window === window &&
            window.windowScene?.activationState == .foregroundActive && window.isKeyWindow &&
            browser.transitionCoordinator == nil
        sessionResult("browser", [visible])
        guard visible else { return }
        browser.revealDocument(at: track, importIfNeeded: false) { url, error in
            let success = error == nil && url?.isFileURL == true
            let same = success && url?.resolvingSymlinksInPath().standardizedFileURL ==
                track.resolvingSymlinksInPath().standardizedFileURL
            sessionResult("revealed", [success, same])
            // Use only the fixed, previously validated fixture path.
            guard same else { return }
            SessionTrack(fileURL: track).checkRead()
        }
        return
    }
    let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.audio], asCopy: false)
    picker.directoryURL = audio
    picker.modalPresentationStyle = .fullScreen
    view.present(picker, animated: false) { sessionResult("picker", [true]) }
}

// Exercise the built-in sampler with the fixture's own two-channel impulse.
// A successful load is insufficient: require silence before a single MIDI
// event, then a finite response from each channel. No speaker or sound bank.
private func renderInstrument(_ folder: URL, firstLaunch: Bool) {
    let file = folder.appendingPathComponent("Audio Files/Track 1.caf")
    let engine = AVAudioEngine()
    let sampler = AVAudioUnitSampler()
    var stages = [false, false, false]
    defer {
        engine.stop()
        sessionResult(firstLaunch ? "sampler" : "sampler-reopened", stages)
    }
    let quantum: AVAudioFrameCount = firstLaunch ? 256 : 1024
    guard let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2),
          let block = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: quantum) else { return }
    engine.attach(sampler)
    engine.connect(sampler, to: engine.mainMixerNode, format: format)
    do {
        try sampler.loadAudioFiles(at: [file])
        stages[0] = true
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: quantum)
        try engine.start()
        func peaks(_ frames: AVAudioFrameCount) throws -> [Float] {
            var peak: [Float] = [0, 0]
            try renderBlocks(engine, block, frames: frames) { rendered in
                guard let channels = rendered.floatChannelData else { throw RenderError.invalidOutput }
                for side in 0..<2 {
                    for i in 0..<Int(rendered.frameLength) {
                        let level = abs(channels[side][i])
                        guard level.isFinite else { throw RenderError.invalidOutput }
                        peak[side] = max(peak[side], level)
                    }
                }
            }
            return peak
        }
        guard try peaks(quantum).allSatisfy({ $0 < 0.00001 }) else { return }
        stages[1] = true
        sampler.startNote(60, withVelocity: 96, onChannel: 0)
        defer { sampler.stopNote(60, onChannel: 0) }
        stages[2] = try peaks(9600).allSatisfy { $0 > 0.0001 }
    } catch { return }
}

func exerciseDocuments(firstLaunch: Bool) {
    guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
    let folder = docs.appendingPathComponent("Studio Session", isDirectory: true)
    Task.detached { coordinateSession(folder, firstLaunch: firstLaunch) }
    // Do not cover the SwiftUI view during the launch, camera and Metal
    // checks. The host requests the picker once those checks have returned.
    Task.detached {
        let trigger = docs.appendingPathComponent(firstLaunch ? "DevProbe-open" : "DevProbe-browse")
        let instrument = docs.appendingPathComponent(firstLaunch ? "DevProbe-play" : "DevProbe-replay")
        for _ in 0..<240 {
            if FileManager.default.fileExists(atPath: instrument.path),
               (try? FileManager.default.removeItem(at: instrument)) != nil {
                renderInstrument(folder, firstLaunch: firstLaunch)
            }
            if FileManager.default.fileExists(atPath: trigger.path) {
                try? FileManager.default.removeItem(at: trigger)
                await showFiles(folder, firstLaunch: firstLaunch)
                return
            }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
    }
}
