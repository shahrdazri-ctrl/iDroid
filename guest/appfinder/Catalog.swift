// SPDX-License-Identifier: GPL-3.0-or-later
// Public software listings only. Keep Apple account state, download and
// purchase flows inside the App Store and StoreKit.
import Foundation
import CoreFoundation

enum CatalogError: Error {
    case invalidSearch, invalidRegion, unavailable, unexpectedData
}

struct Listing: Identifiable, Equatable {
    let id: Int64
    let name: String
    let developer: String
    let price: String?
    let genre: String?
    let version: String?
    let minimumOS: String?
    let size: Int64?
    let webURL: URL
    let storeURL: URL
    let artwork: URL?
    let details: CatalogQuery?
}

struct CatalogQuery: Hashable {
    // Apple serves the editorial pages separately from the charts.
    // Only a region goes to Safari. Never forward a search or invitation.
    enum WebPage: String, CaseIterable, Identifiable {
        case today = "Today"
        case apps = "Apps"
        case games = "Games"

        var id: String { rawValue }

        func url(region: String) -> URL? {
            guard let country = CatalogQuery.country(region) else { return nil }
            return URL(string: "https://apps.apple.com/\(country.lowercased())/iphone/\(rawValue.lowercased())")
        }
    }

    enum Section: String, CaseIterable {
        case free = "Top Free"
        case paid = "Top Paid"
        case search = "Search"
    }

    let section: Section
    let region: String
    let term: String
    private let lookupID: Int64?
    static let maxBytes = 768 * 1024

    static let regions = Set(Locale.Region.isoRegions.map(\.identifier).filter { $0.utf8.count == 2 } + ["XK"])
    private static func country(_ code: String) -> String? {
        guard code.utf8.count == 2, code.utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0) }),
              regions.contains(code.uppercased()) else { return nil }
        return code.uppercased()
    }

    static func initialRegion(_ code: String?) -> String {
        code.flatMap(country) ?? "US"
    }

    private static func label(_ raw: Any?, limit: Int = 160) -> String? {
        guard let raw = raw as? String, raw.utf16.count <= limit, !raw.unicodeScalars.contains(where: {
            switch $0.value {
            case 0...31, 127...159, 0x061c, 0x200e...0x200f, 0x2028...0x202e, 0x2066...0x2069: return true
            default: return false
            }
        }) else { return nil }
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return text.isEmpty ? nil : text
    }

    init(_ section: Section, region: String, term: String = "") throws {
        guard let country = Self.country(region) else { throw CatalogError.invalidRegion }
        self.section = section
        self.region = country.lowercased()
        self.lookupID = nil
        if section == .search {
            guard let text = Self.label(term, limit: 100),
                  !["://", "testflight.apple.com/", "itms-apps:"].contains(where: { text.lowercased().contains($0) })
            else { throw CatalogError.invalidSearch }
            self.term = text
        } else {
            self.term = ""
        }
    }

    // Construct only from a validated chart item. The lookup response
    // uses the software search schema, including regional metadata.
    private init(region: String, lookupID: Int64) {
        self.section = .search
        self.region = region
        self.term = ""
        self.lookupID = lookupID
    }

    var url: URL {
        if let id = lookupID {
            return URL(string: "https://itunes.apple.com/lookup?entity=software&id=\(id)&country=\(region)")!
        }
        if section != .search {
            let list = section == .free ? "top-free" : "top-paid"
            return URL(string: "https://rss.marketingtools.apple.com/api/v2/\(region)/apps/\(list)/25/apps.json")!
        }
        var address = URLComponents(string: "https://itunes.apple.com/search")!
        address.queryItems = [
            URLQueryItem(name: "term", value: term), URLQueryItem(name: "country", value: region),
            URLQueryItem(name: "media", value: "software"), URLQueryItem(name: "entity", value: "software"),
            URLQueryItem(name: "limit", value: "10")
        ]
        // Form query decoders treat an unescaped plus as a space.
        address.percentEncodedQuery = address.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        return address.url!
    }

    private static func decimal(_ raw: String) -> Int64? {
        guard (1...12).contains(raw.utf8.count), raw.first != "0",
              raw.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
        return Int64(raw)
    }

    private static func version(_ raw: Any?) -> String? {
        guard let text = raw as? String, !text.isEmpty, text.utf8.count <= 32,
              text.first != ".", text.last != ".", !text.contains(".."),
              text.utf8.allSatisfy({ $0 == 46 || (48...57).contains($0) }) else { return nil }
        return text
    }

    private static func artwork(_ raw: Any?) -> URL? {
        guard let text = raw as? String, text.utf8.count <= 1024,
              text.hasPrefix("https://is1-ssl.mzstatic.com/image/thumb/"),
              let parts = URLComponents(string: text), parts.query == nil, parts.fragment == nil,
              parts.path.hasSuffix("/100x100bb.png") || parts.path.hasSuffix("/100x100bb.jpg")
        else { return nil }
        return parts.url
    }

    private func listing(_ row: [String: Any]) -> Listing? {
        let search = section == .search
        guard row["kind"] as? String == (search ? "software" : "apps"),
              let name = Self.label(row[search ? "trackName" : "name"]),
              let developer = Self.label(row["artistName"]) else { return nil }
        let raw: String
        if search {
            guard let number = row["trackId"] as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
                  !["f", "d"].contains(String(cString: number.objCType)) else { return nil }
            raw = number.stringValue
        } else {
            guard let text = row["id"] as? String else { return nil }
            raw = text
        }
        guard let id = Self.decimal(raw), let link = row[search ? "trackViewUrl" : "url"] as? String,
              link.hasPrefix("https://apps.apple.com/\(region)/app/"),
              let address = URLComponents(string: link), address.host == "apps.apple.com",
              address.path.hasSuffix("/id\(id)"), address.fragment == nil,
              let canonical = URL(string: "https://apps.apple.com/\(region)/app/id\(id)"),
              let store = URL(string: "itms-apps://apps.apple.com/app/id\(id)") else { return nil }

        // Share the regional page, but give the system store just the
        // verified numeric ID. The selected chart never sets the user's
        // storefront. Neither URL inherits tracking parameters.
        let data = search ? row : [:]
        var price: String?
        if let amount = data["price"] as? NSNumber, CFGetTypeID(amount) != CFBooleanGetTypeID(),
           amount.doubleValue.isFinite, amount.doubleValue >= 0,
           let text = Self.label(data["formattedPrice"], limit: 24), !text.contains("://") {
            price = text
        }
        return Listing(id: id, name: name, developer: developer, price: price,
                       genre: Self.label(data["primaryGenreName"]), version: Self.version(data["version"]),
                       minimumOS: Self.version(data["minimumOsVersion"]),
                       size: Self.decimal(data["fileSizeBytes"] as? String ?? ""), webURL: canonical,
                       storeURL: store, artwork: Self.artwork(row["artworkUrl100"]),
                       details: search ? nil : CatalogQuery(region: region, lookupID: id))
    }

    func parse(_ data: Data) throws -> [Listing] {
        guard data.count <= Self.maxBytes,
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { throw CatalogError.unexpectedData }
        let rows: [Any]
        if section == .search {
            guard let items = json["results"] as? [Any], items.count <= 10,
                  let count = json["resultCount"] as? NSNumber, CFGetTypeID(count) != CFBooleanGetTypeID(),
                  count.stringValue == String(items.count) else { throw CatalogError.unexpectedData }
            rows = items
        } else {
            guard let feed = json["feed"] as? [String: Any],
                  (feed["country"] as? String)?.lowercased() == region,
                  let items = feed["results"] as? [Any], (1...25).contains(items.count)
            else { throw CatalogError.unexpectedData }
            rows = items
        }
        if let id = lookupID {
            guard rows.count == 1, let row = rows[0] as? [String: Any],
                  let item = listing(row), item.id == id else { throw CatalogError.unexpectedData }
            return [item]
        }
        var seen = Set<Int64>()
        var result = [Listing]()
        for case let row as [String: Any] in rows {
            if let entry = listing(row), seen.insert(entry.id).inserted { result.append(entry) }
        }
        if result.isEmpty && !rows.isEmpty { throw CatalogError.unexpectedData }
        return result
    }
}
