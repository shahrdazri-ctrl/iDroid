// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI
import Foundation
import UIKit
import QuartzCore
import Metal
import SQLite3
import WebKit

// Opt-in checks for a developer guest. No external URLs, accounts, sensor data
// or media files. Keep each framework separate so a failing test is identifiable.
@main
struct DevProbeApp: App {
    var body: some Scene { WindowGroup { ProbeView() } }
}

private struct ProbeView: View {
    @Environment(\.scenePhase) private var phase
    @StateObject private var cadence = Cadence()
    @State private var text = ""
    @State private var taps = 0
    @State private var resumes = 0
    @State private var wasAway = false
    @State private var appeared = false
    @AppStorage("launches") private var launches = 0
    @State private var storage = ""
    @State private var metal = ""
    @State private var web = ""
    @State private var webRun = 0
    @State private var gpuRun = 0
    @State private var draw = true

    var body: some View {
        NavigationStack {
            List {
                Section("Interaction") {
                    Text("Launch \(launches) · Returns \(resumes)")
                    Button("Tap count  \(taps)") { taps += 1 }
                    TextField("Try typing here", text: $text)
                    Text("\(text.count) characters · Text stays in memory")
                        .font(.footnote).foregroundColor(.secondary)
                }
                Section("Swift tasks, files and SQLite") {
                    Button("Run storage check") {
                        storage = "Running…"
                        Task {
                            storage = await Task.detached(priority: .userInitiated) {
                                await Task.yield()
                                return storageCheck()
                            }.value
                        }
                    }.disabled(storage == "Running…")
                    if !storage.isEmpty { Text(storage) }
                }
                Section("Metal") {
                    Toggle("Compile shaders and draw", isOn: $draw)
                    Button("Render and check pixels") {
                        let usePipeline = draw
                        gpuRun += 1
                        let current = gpuRun
                        metal = "Running…"
                        Task {
                            let result = await Task.detached(priority: .userInitiated) {
                                metalCheck(draw: usePipeline)
                            }.value
                            if current == gpuRun { metal = result }
                        }
                    }.disabled(metal == "Running…")
                    if !metal.isEmpty { Text(metal) }
                }
                Section("WebKit and JavaScript") {
                    Button("Load a local page") {
                        web = "Loading…"
                        webRun += 1
                    }
                    if webRun > 0 {
                        LocalPage(result: $web).id(webRun).frame(height: 52)
                        Text(web)
                    }
                }
                Section("Display link") {
                    Button("Measure five seconds") { cadence.start() }.disabled(cadence.running)
                    ProgressView(value: cadence.fraction)
                    Text(cadence.result).font(.footnote).monospacedDigit()
                }
            }
            .navigationTitle("DevProbe")
            .onAppear {
                if !appeared { launches += 1; appeared = true }
            }
            .onChange(of: phase) { value in
                if value != .active { cadence.cancel() }
                if value == .background { wasAway = true }
                if value == .active && wasAway { resumes += 1; wasAway = false }
            }
            .onDisappear { cadence.cancel() }
        }
    }
}

private func storageCheck() -> String {
    let fm = FileManager.default
    let dir = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    do {
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: dir) }
        let file = dir.appendingPathComponent("devprobe.txt")
        let data = Data("DevProbe • 文件".utf8)
        try Data([0]).write(to: file)
        try data.write(to: file, options: .atomic)
        guard try Data(contentsOf: file) == data else { return "File contents changed." }

        var db: OpaquePointer?
        defer { if let db = db { sqlite3_close(db) } }
        let path = dir.appendingPathComponent("check.sqlite").path
        guard sqlite3_open(path, &db) == SQLITE_OK else { return "Database open failed." }
        let sql = "BEGIN; CREATE TABLE sample(n); INSERT INTO sample VALUES (19),(23); COMMIT;"
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else { return "Transaction failed." }
        var query: OpaquePointer?
        defer { sqlite3_finalize(query) }
        guard sqlite3_prepare_v2(db, "SELECT sum(n) FROM sample", -1, &query, nil) == SQLITE_OK,
              sqlite3_step(query) == SQLITE_ROW, sqlite3_column_int(query, 0) == 42
        else { return "Database read failed." }
        return "Passed · Swift task, atomic replacement and database transaction"
    } catch {
        return "File operation failed · \((error as NSError).code)"
    }
}

private func metalCheck(draw: Bool) -> String {
    guard let device = MTLCreateSystemDefaultDevice() else { return "Metal device unavailable." }
    let spec = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm, width: 64,
                                                       height: 64, mipmapped: false)
    spec.storageMode = .private
    spec.usage = .renderTarget
    let bytes = 64 * 64 * 4
    guard let texture = device.makeTexture(descriptor: spec),
          let buffer = device.makeBuffer(length: bytes, options: .storageModeShared),
          let queue = device.makeCommandQueue(), let command = queue.makeCommandBuffer()
    else { return "GPU resources unavailable." }
    var pipeline: MTLRenderPipelineState?
    let start = CACurrentMediaTime()
    if draw {
        let msl = """
        #include <metal_stdlib>
        using namespace metal;
        vertex float4 corners(uint id [[vertex_id]]) {
            return float4(id == 1 ? 3.0 : -1.0, id == 2 ? 3.0 : -1.0, 0.0, 1.0);
        }
        fragment float4 solid() { return float4(1.0, 0.0, 0.0, 1.0); }
        """
        do {
            let library = try device.makeLibrary(source: msl, options: nil)
            let descriptor = MTLRenderPipelineDescriptor()
            descriptor.vertexFunction = library.makeFunction(name: "corners")
            descriptor.fragmentFunction = library.makeFunction(name: "solid")
            descriptor.colorAttachments[0].pixelFormat = .rgba8Unorm
            pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
        } catch { return "Shader or pipeline failed · \((error as NSError).code)" }
    }
    let compileTime = (CACurrentMediaTime() - start) * 1000
    let pass = MTLRenderPassDescriptor()
    pass.colorAttachments[0].texture = texture
    pass.colorAttachments[0].clearColor = MTLClearColorMake(draw ? 0 : 1, 0, 0, 1)
    pass.colorAttachments[0].loadAction = .clear
    pass.colorAttachments[0].storeAction = .store
    guard let render = command.makeRenderCommandEncoder(descriptor: pass)
    else { return "Render encoder unavailable." }
    if let pipeline = pipeline {
        render.setRenderPipelineState(pipeline)
        render.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
    }
    render.endEncoding()
    guard let copy = command.makeBlitCommandEncoder() else { return "Blit encoder unavailable." }
    copy.copy(from: texture, sourceSlice: 0, sourceLevel: 0,
              sourceOrigin: MTLOrigin(x: 0, y: 0, z: 0),
              sourceSize: MTLSize(width: 64, height: 64, depth: 1),
              to: buffer, destinationOffset: 0, destinationBytesPerRow: 256, destinationBytesPerImage: bytes)
    copy.endEncoding()
    let done = DispatchSemaphore(value: 0)
    command.addCompletedHandler { _ in done.signal() }
    command.commit()
    guard done.wait(timeout: .now() + 10) == .success else { return "No completion after ten seconds." }
    guard command.status == .completed else { return "GPU command failed." }
    defer { withExtendedLifetime(buffer) {} }
    let raw = buffer.contents().assumingMemoryBound(to: UInt8.self)
    for i in stride(from: 0, to: bytes, by: 4) {
        if raw[i] != 255 || raw[i+1] != 0 || raw[i+2] != 0 || raw[i+3] != 255 {
            return "Unexpected pixel at index \(i/4)."
        }
    }
    return "Passed · 4,096 RGBA pixels verified" +
        (draw ? String(format: " · pipeline %.2f ms", compileTime) : "")
}

private struct LocalPage: UIViewRepresentable {
    @Binding var result: String
    func makeCoordinator() -> Delegate { Delegate($result) }
    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let page = WKWebView(frame: .zero, configuration: configuration)
        page.navigationDelegate = context.coordinator
        page.loadHTMLString("""
        <meta name="viewport" content="width=device-width">
        <body style="font:18px system-ui">Local page</body>
        """, baseURL: nil)
        return page
    }
    func updateUIView(_ page: WKWebView, context: Context) {}
    static func dismantleUIView(_ page: WKWebView, coordinator: Delegate) {
        coordinator.active = false
        page.navigationDelegate = nil
        page.stopLoading()
    }
    final class Delegate: NSObject, WKNavigationDelegate {
        let result: Binding<String>
        var active = true
        init(_ result: Binding<String>) { self.result = result }
        func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) {
            view.evaluateJavaScript("document.body.textContent = 'Local page · ' + (6*7)") { [weak self] answer, _ in
                guard let self = self, self.active else { return }
                self.result.wrappedValue = (answer as? String) == "Local page · 42"
                    ? "Passed · JavaScript updated the page" : "JavaScript failed."
            }
        }
        func webView(_ view: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            result.wrappedValue = "Page load failed."
        }
        func webView(_ view: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
                     withError error: Error) {
            result.wrappedValue = "WebKit could not start the load."
        }
        func webViewWebContentProcessDidTerminate(_ view: WKWebView) {
            result.wrappedValue = "Web content process exited."
        }
    }
}

@MainActor
private final class Cadence: NSObject, ObservableObject {
    @Published var fraction = 0.0
    @Published var result = "Measures callback rate and gaps in this app."
    @Published var running = false
    private var link: CADisplayLink?
    private var gaps = [Double]()
    private var first = 0.0
    private var previous = 0.0

    func start() {
        cancel()
        running = true
        fraction = 0
        result = "Measuring…"
        gaps.removeAll(keepingCapacity: true)
        first = 0
        let display = CADisplayLink(target: self, selector: #selector(tick(_:)))
        display.preferredFrameRateRange = CAFrameRateRange(minimum: 30, maximum: 120, preferred: 120)
        display.add(to: .main, forMode: .common)
        link = display
        DispatchQueue.main.asyncAfter(deadline: .now() + 7) { [weak self, weak display] in
            if let display = display, self?.link === display { self?.cancel() }
        }
    }
    func cancel() {
        link?.invalidate()
        link = nil
        if running { result = "Interrupted or timed out. Try again in the foreground." }
        running = false
    }
    @objc private func tick(_ sender: CADisplayLink) {
        guard sender === link else { return }
        let now = CACurrentMediaTime()
        if first == 0 { first = now; previous = now; return }
        let duration = now - first
        gaps.append((now - previous) * 1000)
        previous = now
        fraction = min(1, duration / 5)
        if duration >= 5 {
            cancel()
            let sorted = gaps.sorted()
            let p95 = sorted[(sorted.count * 95 - 1) / 100]
            result = String(format: "%.1f callbacks/s · p95 gap %.1f ms · max %.1f ms",
                            Double(gaps.count) / duration, p95, sorted.last ?? 0)
        }
    }
}
