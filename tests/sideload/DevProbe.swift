// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI
import Foundation
import UIKit
import QuartzCore
import Metal
import SQLite3
import WebKit
import CoreData
import Security
#if IDROID_SESSION_TEST
import AuthenticationServices
import Darwin
import Network
import StoreKit
import AVFoundation
import CoreMedia
#endif

// Opt-in checks for a developer guest. No credentials or sensor data.
// Keep each framework separate so a failing test is identifiable.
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
    @State private var records = ""
    @State private var marker = ""
    @State private var metal = ""
    @State private var web = ""
    @State private var webRun = 0
    @State private var gpuRun = 0
    @State private var draw = true

    var body: some View {
        NavigationStack {
            List {
                #if IDROID_SESSION_TEST
                Section("Local web content") {
                    LocalPage(result: $web).frame(height: 52)
                }
                #endif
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
                Section("Core Data and Keychain") {
                    Button("Save and fetch a Core Data record") {
                        records = "Running…"
                        Task {
                            records = await Task.detached { coreDataCheck() }.value
                        }
                    }.disabled(records == "Running…")
                    if !records.isEmpty { Text(records) }
                    Button("Check a local Keychain test marker") {
                        marker = "Running…"
                        Task {
                            marker = await Task.detached { markerCheck() }.value
                        }
                    }.disabled(marker == "Running…")
                    if !marker.isEmpty { Text(marker) }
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
                if !appeared {
                    launches += 1
                    appeared = true
                    #if IDROID_SESSION_TEST
                    exerciseDeveloperSession(launches: launches)
                    #endif
                }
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

#if IDROID_SESSION_TEST
// The disposable SwiftUI build compares the two public storefront APIs
// without requesting a transaction, receipt or login.
// Each worker publishes only boolean results to its own app container.
func sessionResult(_ name: String, _ checks: [Bool]) {
    guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
    let flags = checks.map { $0 ? "+" : "-" }.joined()
    try? Data(flags.utf8).write(to: docs.appendingPathComponent("DevProbe-" + name), options: .atomic)
}

// Observe StoreKit's own recommendation UI separately from a product
// sheet. A presentation callback does not mean a listing was visible.
// Never copy error descriptions, underlying requests or account data.
private final class Recommendation: NSObject, SKOverlayDelegate {
    private var overlay: SKOverlay?
    @MainActor static let current = Recommendation()

    // Only the public StoreKit error cases. Unknown is an explicit code,
    // separate from an unrecognized error or a different framework.
    private func report(requested: Bool, presented: Bool, failure: Error? = nil) {
        let known: [SKError.Code] = [.overlayTimeout, .overlayInvalidConfiguration,
            .overlayPresentedInBackgroundScene, .overlayCancelled, .storeProductNotAvailable,
            .unknown, .unsupportedPlatform, .clientInvalid, .cloudServiceNetworkConnectionFailed,
            .privacyAcknowledgementRequired, .unauthorizedRequestData, .paymentNotAllowed]
        let issue = failure as NSError?
        let store = issue?.domain == SKErrorDomain
        let flags = [requested, presented, store, issue?.domain == NSURLErrorDomain]
        sessionResult("overlay", flags + known.map { store && $0.rawValue == issue?.code })
    }

    @MainActor func present() {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive }
        guard scenes.count == 1, scenes[0].keyWindow != nil, overlay == nil,
              UIApplication.shared.applicationState == .active,
              SKPaymentQueue.default().storefront != nil else {
            report(requested: false, presented: false)
            return
        }
        let config = SKOverlay.AppConfiguration(appIdentifier: "899247664", position: .bottom)
        config.userDismissible = true
        let recommendation = SKOverlay(configuration: config)
        overlay = recommendation
        recommendation.delegate = self
        recommendation.present(in: scenes[0])
    }

    func storeOverlayDidFinishPresentation(_ overlay: SKOverlay, transitionContext: SKOverlay.TransitionContext) {
        report(requested: true, presented: true)
    }

    func storeOverlayDidFailToLoad(_ overlay: SKOverlay, error: Error) {
        report(requested: true, presented: false, failure: error)
    }
}

// Compare the same public TestFlight sheet as LaunchProbe, this time
// after Storefront.current and the payment queue both returned a region
// in this process. A fresh host-side marker selects this comparison before
// first launch or after a store error. Never inspect accounts or invoke a purchase.
@MainActor
private func compareStoreSheet() async {
    let files = FileManager.default
    guard let docs = files.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
    let trigger = docs.appendingPathComponent("DevProbe-show-testflight")
    let overlay = docs.appendingPathComponent("DevProbe-show-overlay")
    for _ in 0..<100 {
        guard !Task.isCancelled else { return }
        if files.fileExists(atPath: overlay.path) {
            guard !files.fileExists(atPath: trigger.path), (try? files.removeItem(at: overlay)) != nil else { return }
            Recommendation.current.present()
            return
        }
        if files.fileExists(atPath: trigger.path) {
            guard (try? files.removeItem(at: trigger)) != nil else { return }
            guard UIApplication.shared.applicationState == .active,
                  SKPaymentQueue.default().storefront != nil else {
                sessionResult("sheet", [false, false, false])
                return
            }
            let controller = SKStoreProductViewController()
            let parameters: [String: Any] = [SKStoreProductParameterITunesItemIdentifier: NSNumber(value: 899247664)]
            guard (try? await controller.loadProduct(withParameters: parameters)) == true else {
                sessionResult("sheet", [true, false, false])
                return
            }
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
                .filter { $0.activationState == .foregroundActive }
            guard scenes.count == 1, let root = scenes[0].keyWindow?.rootViewController,
                  root.viewIfLoaded?.window != nil, root.presentedViewController == nil else {
                sessionResult("sheet", [true, true, false])
                return
            }
            root.present(controller, animated: false) { sessionResult("sheet", [true, true, true]) }
            return
        }
        try? await Task.sleep(nanoseconds: 1_000_000_000)
    }
}

@MainActor
private func checkAppPlatform() {
    // Use only public app APIs. Record comparisons, never host names,
    // network identifiers, user agent strings or account data.
    var system = utsname()
    let named = uname(&system) == 0
    let machine = withUnsafeBytes(of: &system.machine) { bytes in
        bytes.prefix { $0 != 0 }.elementsEqual("iPhone14,7".utf8)
    }
    let device = UIDevice.current
    let process = ProcessInfo.processInfo
    // Ordinary app-visible profile only. Do not request a serial number,
    // vendor identifier or any credentials. None of these checks can
    // establish whether a service will authorize the device.
    func matches(_ key: String, _ expected: String) -> Bool {
        var bytes = [UInt8](repeating: 0, count: 64)
        var size = bytes.count
        let rc = bytes.withUnsafeMutableBytes { buffer in
            sysctlbyname(key, buffer.baseAddress, &size, nil, 0)
        }
        return rc == 0 && size == expected.utf8.count + 1 &&
               bytes.prefix(size).elementsEqual(Array(expected.utf8) + [0])
    }
    let version = process.operatingSystemVersion
    let parts = device.systemVersion.split(separator: ".").compactMap { Int($0) }
    let release = [version.majorVersion, version.minorVersion, version.patchVersion]
    sessionResult("profile", [
        matches("hw.machine", "iPhone14,7"), matches("hw.model", "D27AP"),
        matches("hw.product", "iPhone14,7"), matches("hw.target", "D27AP"),
        matches("kern.osproductversion", device.systemVersion),
        parts == release || (version.patchVersion == 0 && parts == Array(release.prefix(2))),
        process.processorCount >= process.activeProcessorCount && process.activeProcessorCount > 0,
        process.physicalMemory > 0
    ])
    let bounds = UIScreen.main.bounds.size
    let portrait = CGSize(width: min(bounds.width, bounds.height), height: max(bounds.width, bounds.height))
    sessionResult("platform", [
        named && machine, device.systemName == "iOS", device.model == "iPhone",
        device.userInterfaceIdiom == .phone, !process.isMacCatalystApp, !process.isiOSAppOnMac,
        UIScreen.main.scale == 3, portrait == CGSize(width: 360, height: 772),
        portrait == CGSize(width: 390, height: 844)
    ])
    // Construct an empty request like an app preparing a sign-in button.
    // No controller is presented, no scopes requested and nothing is sent.
    let request = ASAuthorizationAppleIDProvider().createRequest()
    sessionResult("request", [request.provider is ASAuthorizationAppleIDProvider,
                              request.requestedScopes?.isEmpty ?? true])
}

@MainActor
private func sessionResources() {
    func matches(_ name: String, _ scale: CGFloat) -> Bool {
        let traits = UITraitCollection(displayScale: scale)
        guard let image = UIImage(named: name, in: .main, compatibleWith: traits),
              let pixels = image.cgImage else { return false }
        return image.scale == scale && image.size == CGSize(width: 6, height: 4)
            && pixels.width == Int(6 * scale) && pixels.height == Int(4 * scale)
    }
    sessionResult("resources", [
        Bundle.main.url(forResource: "Assets", withExtension: "car") != nil,
        matches("ProbeChip", 3), matches("ProbeChip", 2), matches("LooseChip", 3),
        UIImage(named: "ProbeMissing", in: .main, compatibleWith: nil) == nil
    ])
}

@MainActor
private func exerciseDeveloperSession(launches: Int) {
    sessionResult("view", [true])
    if launches == 1 { Task { await awaitTransferCheck() } }
    checkAppPlatform()
    sessionResources()
    exerciseDocuments(firstLaunch: launches == 1)
    // Compare the public path in a normal app with the installer service.
    // Distinguish fresh launches and reboots without publishing addresses.
    let monitor = NWPathMonitor()
    let queue = DispatchQueue(label: "dev.idroid.tests.network")
    monitor.pathUpdateHandler = { path in
        sessionResult(launches == 1 ? "network" : "restarted-network",
                      [path.status == .satisfied, path.usesInterfaceType(.wiredEthernet),
                       path.usesInterfaceType(.wifi), path.usesInterfaceType(.cellular),
                       path.supportsDNS, path.supportsIPv4, path.supportsIPv6,
                       path.isExpensive, path.isConstrained])
        monitor.cancel()
    }
    monitor.start(queue: queue)
    queue.asyncAfter(deadline: .now() + 10) { monitor.cancel() }
    Task { @MainActor in
        // Both checks must run in the same app and on the same boot.
        // The payment queue can take time to publish its initial value.
        // Never write the storefront, region or any account information.
        let file = launches == 1 ? "storefront" : "restarted-storefront"
        let queue = SKPaymentQueue.default()
        let initial = queue.storefront != nil
        let modern = await Storefront.current != nil
        sessionResult("store", [modern])
        let after = queue.storefront != nil
        try? await Task.sleep(nanoseconds: 3_000_000_000)
        let settled = queue.storefront != nil
        sessionResult(file, [initial, modern, after, settled])
        if launches == 1 && modern && settled { await compareStoreSheet() }
    }
    Task.detached {
        // Verify actual pixels, keeping device discovery separate from
        // encoding a pass and compiling an application shader.
        let enabled = MTLCreateSystemDefaultDevice() != nil
        sessionResult("metal", [enabled])
        let cleared = enabled && metalCheck(draw: false).hasPrefix("Passed")
        sessionResult("clear", [cleared])
        sessionResult("draw", [cleared && metalCheck(draw: true).hasPrefix("Passed")])
    }
    Task.detached {
        let storage = storageCheck().hasPrefix("Passed")
        let records = coreDataCheck().hasPrefix("Passed")
        let marker = markerCheck()
        sessionResult("previous", [launches > 1, marker.hasPrefix("Existing marker")])
        sessionResult("local", [storage, records, marker.hasPrefix("Marker created") || marker.hasPrefix("Existing marker")])
    }
    Task.detached {
        // Ask only for published devices. No capture, prompts or media.
        func found(_ lens: AVCaptureDevice.DeviceType, _ side: AVCaptureDevice.Position) -> Bool {
            let scan = AVCaptureDevice.DiscoverySession(deviceTypes: [lens], mediaType: .video, position: side)
            return !scan.devices.isEmpty
        }
        let published = [found(.builtInWideAngleCamera, .back),
                         found(.builtInUltraWideCamera, .back),
                         found(.builtInWideAngleCamera, .front)]
        // A name in discovery does not establish that the device exposes
        // a format the client can use. Do not request access or start IO.
        let access = AVCaptureDevice.authorizationStatus(for: .video)
        let main = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
        let usable = main?.formats.contains { format in
            let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
            return size.width >= 640 && size.height >= 480 && format.videoSupportedFrameRateRanges.contains {
                $0.minFrameRate <= 30 && $0.maxFrameRate >= 30
            }
        }
        sessionResult("camera-profile", [main?.isConnected == true, usable == true,
                                         access == .authorized, access == .notDetermined])
        sessionResult("cameras", published)
    }
}
#endif

private func coreDataCheck() -> String {
    let field = NSAttributeDescription()
    field.name = "sampleValue"
    field.attributeType = .integer64AttributeType
    field.isOptional = false
    let entity = NSEntityDescription()
    entity.name = "Probe"
    entity.managedObjectClassName = NSStringFromClass(NSManagedObject.self)
    entity.properties = [field]
    let model = NSManagedObjectModel()
    model.entities = [entity]
    let coordinator = NSPersistentStoreCoordinator(managedObjectModel: model)
    do {
        _ = try coordinator.addPersistentStore(ofType: NSInMemoryStoreType,
                                                configurationName: nil, at: nil, options: nil)
        let context = NSManagedObjectContext(concurrencyType: .privateQueueConcurrencyType)
        return try context.performAndWait {
            context.persistentStoreCoordinator = coordinator
            let record = NSManagedObject(entity: entity, insertInto: context)
            record.setValue(NSNumber(value: 42), forKey: "sampleValue")
            try context.save()
            context.reset()
            let result = try context.fetch(NSFetchRequest<NSManagedObject>(entityName: "Probe"))
            guard result.count == 1, (result[0].value(forKey: "sampleValue") as? NSNumber)?.intValue == 42
            else { return "Core Data value changed." }
            return "Passed · Core Data save, reset and fetch"
        }
    } catch {
        return "Core Data failed · \((error as NSError).code)"
    }
}

private func markerCheck() -> String {
    // Use a single app-local test item, never enumerate or update other entries.
    let item: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                               kSecAttrService as String: "dev.idroid.tests.developer.marker",
                               kSecAttrAccount as String: "probe-v1"]
    let expected = Data("DevProbe marker".utf8)
    var read = item
    read[kSecReturnData as String] = true
    read[kSecMatchLimit as String] = kSecMatchLimitOne
    var bytes: CFTypeRef?
    var status = SecItemCopyMatching(read as CFDictionary, &bytes)
    let create = status == errSecItemNotFound
    if create {
        var addition = item
        addition[kSecValueData as String] = expected
        addition[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        status = SecItemAdd(addition as CFDictionary, nil)
        guard status == errSecSuccess else { return "Keychain add failed · \(status)" }
        status = SecItemCopyMatching(read as CFDictionary, &bytes)
    }
    guard status == errSecSuccess else { return "Keychain read failed · \(status)" }
    guard (bytes as? Data) == expected else { return "Keychain marker differs." }
    return create ? "Marker created and read. Reopen and check again." : "Existing marker read."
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
            #if IDROID_SESSION_TEST
            view.evaluateJavaScript("""
                [navigator.platform === 'iPhone', navigator.userAgent.includes('iPhone'),
                 navigator.maxTouchPoints > 0, 6 * 7 === 42]
                """) { answer, _ in
                if let flags = answer as? [Bool], flags.count == 4 {
                    sessionResult("webkit", flags)
                }
            }
            #endif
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
