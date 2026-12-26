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
    let entry: Listing
    @State private var showPage = false
    @State private var showCard = false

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
                    Link(destination: entry.webURL) {
                        Label("Open in App Store", systemImage: "arrow.up.right.square")
                            .font(.headline).frame(maxWidth: .infinity, minHeight: 32)
                    }
                    .buttonStyle(.borderedProminent)
                }.padding(.vertical, 8)
            } footer: {
                Text("Check the price in the App Store. Apple handles sign-in and downloads. Protected apps can’t run in this guest.")
            }

            if entry.version != nil || entry.minimumOS != nil || entry.genre != nil || entry.size != nil {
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
                Button { showCard = true } label: {
                    Label("Show App Store card", systemImage: "rectangle.bottomthird.inset.filled")
                }
                ShareLink(item: entry.webURL)
            } footer: {
                Text(entry.webURL.absoluteString).textSelection(.enabled)
            }
        }
        .navigationTitle("App Details")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showPage) { WebListing(url: entry.webURL).ignoresSafeArea() }
        .appStoreOverlay(isPresented: $showCard) {
            let configuration = SKOverlay.AppConfiguration(appIdentifier: String(entry.id), position: .bottom)
            configuration.userDismissible = true
            return configuration
        }
    }
}

private struct WebListing: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> SFSafariViewController {
        SFSafariViewController(url: url)
    }
    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}
