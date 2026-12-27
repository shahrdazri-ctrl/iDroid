// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI
import SafariServices
import ImageIO
import StoreKit

// Visible cells request only Apple's small thumbnail. Reuse completed icons
// while moving between charts and details. Never load a large image for a row.
struct Artwork: View {
    let entry: Listing
    let side: CGFloat
    @State private var image: UIImage?

    private static let images: NSCache<NSURL, UIImage> = {
        let cache = NSCache<NSURL, UIImage>()
        cache.countLimit = 64
        cache.totalCostLimit = 3 * 1024 * 1024
        return cache
    }()

    var body: some View {
        let mask = RoundedRectangle(cornerRadius: side * 0.225, style: .continuous)
        ZStack {
            if let image = image {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Color.indigo.opacity(0.12)
                Text(String(entry.name.prefix(1)))
                    .font(.system(size: side * 0.42, weight: .semibold, design: .rounded))
                    .foregroundStyle(.indigo)
            }
        }
        .frame(width: side, height: side)
        .clipShape(mask)
        .overlay(mask.strokeBorder(.primary.opacity(0.09), lineWidth: 0.5))
        .accessibilityHidden(true)
        .task(id: entry.artwork) {
            image = nil
            guard let url = entry.artwork else { return }
            if let cached = Self.images.object(forKey: url as NSURL) {
                image = cached
                return
            }
            if let decoded = try? await Self.decode(entry), !Task.isCancelled {
                Self.images.setObject(decoded, forKey: url as NSURL, cost: 100 * 100 * 4)
                image = decoded
            }
        }
    }

    nonisolated private static func decode(_ entry: Listing) async throws -> UIImage? {
        let bytes = try await entry.thumbnail()
        try Task.checkCancellation()
        guard let source = CGImageSourceCreateWithData(bytes as CFData, nil) else { return nil }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceThumbnailMaxPixelSize: 100,
                                        kCGImageSourceShouldCacheImmediately: true]
        guard let thumb = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: thumb)
    }
}

struct ListingView: View {
    let summary: Listing
    @Environment(\.openURL) private var openURL
    @State private var metadata: Listing?
    @State private var retry = 0
    @State private var failed = false
    @State private var showPage = false
    @State private var storeLinkFailed = false
    @StateObject private var card = StoreCard()
    @StateObject private var sheet = StoreSheet()

    private var entry: Listing {
        if let metadata, metadata.webURL == summary.webURL { return metadata }
        return summary
    }

    var body: some View {
        List {
            Section {
                VStack(alignment: .leading, spacing: 18) {
                    HStack(spacing: 16) {
                        Artwork(entry: entry, side: 84)
                        VStack(alignment: .leading, spacing: 6) {
                            Text(entry.name).font(.title3.bold())
                            Text(entry.developer).foregroundStyle(.secondary)
                            if let price = entry.price {
                                Text(price).font(.subheadline.weight(.medium)).foregroundStyle(.indigo)
                            }
                        }
                    }
                    Button {
                        // A recommendation can still be loading when the
                        // user decides to open the native store directly.
                        card.dismiss()
                        storeLinkFailed = false
                        openURL(entry.storeURL) { accepted in
                            storeLinkFailed = !accepted
                        }
                    } label: {
                        Text("Open in App Store")
                            .font(.headline)
                            .foregroundStyle(.primary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: .infinity, minHeight: 48)
                            .background(.indigo.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(sheet.busy)
                    if storeLinkFailed {
                        Text("iOS couldn’t open the App Store. Try Preview with StoreKit or view Apple’s web page.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    sheetAction
                }.padding(.vertical, 8)
            } footer: {
                Text("Check the price in the App Store. Apple handles downloads. Protected apps can’t run in this guest.")
            }

            if entry.details != nil {
                Section("Details") {
                    if failed {
                        Text("Price and version details are unavailable.").foregroundStyle(.secondary)
                        Button("Try Again") { retry += 1 }
                    } else {
                        ProgressView("Loading details…")
                    }
                }
            } else if entry.version != nil || entry.minimumOS != nil || entry.genre != nil || entry.size != nil {
                Section("Details") {
                    if let category = entry.genre { LabeledContent("Category", value: category) }
                    if let version = entry.version { LabeledContent("Version", value: version) }
                    if let minimum = entry.minimumOS { LabeledContent("Requires", value: "iOS \(minimum) or later") }
                    if let size = entry.size {
                        LabeledContent("Size", value: ByteCountFormatter.string(fromByteCount: size, countStyle: .file))
                    }
                }
            }
            Section {
                Button { showPage = true } label: {
                    Label("View Apple’s web page", systemImage: "safari")
                }
                cardAction
                ShareLink(item: entry.webURL)
            } footer: {
                Text(entry.webURL.absoluteString).textSelection(.enabled)
            }
            .disabled(sheet.busy)
        }
        .navigationTitle("App Details")
        .navigationBarTitleDisplayMode(.inline)
        .task(id: retry) {
            // Fetch one selected chart item, never the entire chart.
            // Retain links and the original title if the lookup fails.
            guard let query = entry.details else { return }
            failed = false
            do {
                let products = try await query.fetch()
                try Task.checkCancellation()
                guard let product = products.first, product.webURL == summary.webURL else {
                    throw CatalogError.unexpectedData
                }
                metadata = product
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
        .sheet(isPresented: $showPage) { WebListing(url: entry.webURL).ignoresSafeArea() }
        .onDisappear {
            sheet.cancelLoading()
            card.dismiss()
        }
    }

    @ViewBuilder private var sheetAction: some View {
        switch sheet.state {
        case .loading:
            HStack(spacing: 12) {
                ProgressView()
                Text("Loading product…")
                Spacer()
                Button("Cancel") { sheet.cancelLoading() }.buttonStyle(.borderless)
            }
        case .presented:
            EmptyView()
        case .idle, .failed:
            Button { sheet.show(entry.id) } label: {
                Label("Preview with StoreKit", systemImage: "rectangle.portrait.on.rectangle.portrait")
                    .frame(maxWidth: .infinity, minHeight: 36)
            }
            .buttonStyle(.borderless)
            .disabled(card.busy)
            if case .failed(let explanation) = sheet.state {
                Text(explanation).font(.footnote).foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder private var cardAction: some View {
        switch card.state {
        case .loading:
            HStack(spacing: 12) {
                ProgressView()
                Text("Loading App Store card…")
                Spacer()
                Button("Cancel") { card.dismiss() }.buttonStyle(.borderless)
            }
        case .visible:
            Button("Dismiss App Store card") { card.dismiss() }
        case .idle, .failed:
            Button { card.show(entry.id) } label: {
                Label("Show App Store card", systemImage: "rectangle.bottomthird.inset.filled")
            }
            if case .failed(let explanation) = card.state {
                Text(explanation).font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

// Keep StoreKit in charge of the actual card. A scene can be covered,
// disappear or reject a recommendation without ever drawing one.
private final class CardEvents: NSObject, SKOverlayDelegate {
    enum Event: Sendable { case presented, dismissed, failed(Int?) }
    private let receive: @MainActor @Sendable (Event) -> Void

    init(_ receive: @escaping @MainActor @Sendable (Event) -> Void) {
        self.receive = receive
    }

    // SKOverlayDelegate does not require callbacks on the main actor.
    // Only pass a value to SwiftUI. Keep StoreKit objects and NSError on
    // the calling thread and deliver events in their original order.
    private func send(_ event: Event) {
        DispatchQueue.main.async { [receive] in receive(event) }
    }

    func storeOverlayDidFinishPresentation(_ overlay: SKOverlay, transitionContext: SKOverlay.TransitionContext) {
        send(.presented)
    }

    func storeOverlayDidFinishDismissal(_ overlay: SKOverlay, transitionContext: SKOverlay.TransitionContext) {
        send(.dismissed)
    }

    func storeOverlayDidFailToLoad(_ overlay: SKOverlay, error: Error) {
        let failure = error as NSError
        send(.failed(failure.domain == SKErrorDomain ? failure.code : nil))
    }
}

@MainActor
private final class StoreCard: ObservableObject {
    enum State { case idle, loading, visible, failed(String) }
    @Published private(set) var state = State.idle
    private var current: SKOverlay?
    private var events: CardEvents?
    private weak var scene: UIWindowScene?
    var busy: Bool { current != nil }

    func show(_ id: Int64) {
        guard current == nil else { return }
        let active = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive && $0.keyWindow != nil }
        guard active.count == 1, let window = active.first else {
            state = .failed("Return to App Finder and try again.")
            return
        }
        let config = SKOverlay.AppConfiguration(appIdentifier: String(id), position: .bottom)
        config.userDismissible = true
        let overlay = SKOverlay(configuration: config)
        scene = window
        current = overlay
        state = .loading
        let events = CardEvents { [weak self, weak overlay] event in
            guard let self, let overlay, self.current === overlay else { return }
            switch event {
            case .presented: self.state = .visible
            case .dismissed: self.clear()
            case .failed(let code): self.failed(code)
            }
        }
        self.events = events
        overlay.delegate = events
        overlay.present(in: window)
    }

    func dismiss() {
        guard current != nil else { return }
        let window = scene
        clear()
        if let window { SKOverlay.dismiss(in: window) }
    }

    private func clear() {
        current?.delegate = nil
        current = nil
        events = nil
        scene = nil
        state = .idle
    }

    private func failed(_ value: Int?) {
        clear()
        let code = value.flatMap { SKError.Code(rawValue: $0) }
        switch code {
        case .overlayCancelled: break
        case .overlayPresentedInBackgroundScene:
            state = .failed("Return to App Finder and try again.")
        case .storeProductNotAvailable:
            state = .failed("This app is unavailable in the current App Store region. The chart region only changes public listings.")
        case .overlayTimeout:
            state = .failed("The App Store card timed out. Check your network or view Apple’s web page.")
        case .unsupportedPlatform, .clientInvalid:
            state = .failed("StoreKit can’t show a card here. You can still view Apple’s web page.")
        default:
            state = .failed("The App Store couldn’t load this card. Try Apple’s web page above.")
        }
    }
}

struct WebListing: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> SFSafariViewController {
        SFSafariViewController(url: url)
    }
    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}
