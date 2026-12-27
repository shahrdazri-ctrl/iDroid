// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

@main
struct AppFinderTests {
    static func main() throws {
        let request = try CatalogQuery(.search, region: "US", term: " A+B & 音楽 ")
        precondition(request.url.absoluteString ==
            "https://itunes.apple.com/search?term=A%2BB%20%26%20%E9%9F%B3%E6%A5%BD&country=us&media=software&entity=software&limit=10")
        for term in ["", "  ", "name\n", "ads\u{202e}", "itms-apps:anything",
                     "testflight.apple.com/join/code", "https://example.invalid", String(repeating: "a", count: 101)] {
            precondition((try? CatalogQuery(.search, region: "US", term: term)) == nil)
        }
        for region in ["ZZ", "us/", "U", "ɪs", "ß", "a1", "u\u{0000}", "../us", "US?term=test"] {
            precondition((try? CatalogQuery(.free, region: region)) == nil)
            precondition(CatalogQuery.WebPage.today.url(region: region) == nil)
            precondition(CatalogQuery.initialRegion(region) == "US")
        }
        let pages = CatalogQuery.WebPage.allCases
        precondition(pages.map(\.id) == ["Today", "Apps", "Games"])
        for region in ["us", "GB", "Jp", "tr", "Ca"] {
            for (page, path) in zip(pages, ["today", "apps", "games"]) {
                precondition(page.url(region: region)?.absoluteString ==
                             "https://apps.apple.com/\(region.lowercased())/iphone/\(path)")
            }
        }
        precondition(CatalogQuery.initialRegion(nil) == "US")
        precondition(CatalogQuery.initialRegion("xk") == "XK")
        let row = #"{"kind":"software","trackName":"Travel","artistName":"Studio","trackId":12345,"trackViewUrl":"https://apps.apple.com/us/app/travel/id12345?uo=4","primaryGenreName":"Travel","price":0.0,"formattedPrice":"Free","fileSizeBytes":"40000","version":"1.4.1","minimumOsVersion":"17.0"}"#
        func search(_ contents: String, _ count: Int = 1) throws -> [Listing] {
            try request.parse(Data(#"{"resultCount":\#(count),"results":[\#(contents)]}"#.utf8))
        }
        let results = try search(row + "," + row, 2)
        precondition(results.count == 1)
        let product = results[0]
        precondition(product.id == 12345 && product.webURL.absoluteString == "https://apps.apple.com/us/app/id12345")
        precondition(product.storeURL.absoluteString == "itms-apps://apps.apple.com/app/id12345")
        precondition(product.developer == "Studio" && product.name == "Travel" && product.version == "1.4.1")
        precondition(product.price == "Free" && product.size == 40000 && product.minimumOS == "17.0")
        precondition(product.details == nil)
        for host in ["is1-ssl.mzstatic.com", "is1-ssl.mzstatic.com.example.org", "is1-ssl.mzstatic.com@invalid"] {
            let picture = "https://\(host)/image/thumb/path/100x100bb.png"
            let pictured = try search(row.replacingOccurrences(of: "{", with: "{\"artworkUrl100\":\"\(picture)\","))
            precondition((pictured[0].artwork != nil) == (host == "is1-ssl.mzstatic.com"))
        }
        precondition((try? search("", 0))?.isEmpty == true)
        precondition((try? search(row, 2)) == nil)
        for (field, bad) in [
            (":12345", ":12345.0"), (":12345", ":true"), (":12345", #":"12345""#),
            ("id12345", "id123456"), ("/us/", "/gb/"), ("https:", "http:"),
            ("apps.apple.com", "apps.apple.com.example.org"), ("Studio", #"test\nname"#),
            ("Studio", #"test\u202ename"#), ("software", "music")
        ] {
            precondition((try? search(row.replacingOccurrences(of: field, with: bad))) == nil)
        }
        let missing = try search(row.replacingOccurrences(of: "Free", with: #"Free\n"#)
            .replacingOccurrences(of: "1.4.1", with: "1..4").replacingOccurrences(of: "40000", with: "-50"))
        precondition(missing[0].price == nil && missing[0].version == nil && missing[0].size == nil)
        let chart = #"{"feed":{"country":"jp","results":[{"kind":"apps","name":"Books","artistName":"Studio","id":"97","url":"https://apps.apple.com/jp/app/id97"}]}}"#
        let data = Data(chart.utf8)
        for (section, path) in [(CatalogQuery.Section.free, "free"), (.paid, "paid")] {
            let source = try CatalogQuery(section, region: "JP")
            precondition(source.url.absoluteString ==
                "https://rss.marketingtools.apple.com/api/v2/jp/apps/top-\(path)/25/apps.json")
            let apps = try source.parse(data)
            precondition(apps.count == 1 && apps[0].id == 97 && apps[0].price == nil)
            precondition(apps[0].storeURL.absoluteString == "itms-apps://apps.apple.com/app/id97")
            guard let lookup = apps[0].details else { preconditionFailure("missing item lookup") }
            precondition(lookup.url.absoluteString == "https://itunes.apple.com/lookup?entity=software&id=97&country=jp")
            let detail = row.replacingOccurrences(of: "12345", with: "97").replacingOccurrences(of: "/us/", with: "/jp/")
            func resolve(_ rows: String, count: Int = 1) throws -> [Listing] {
                try lookup.parse(Data(#"{"resultCount":\#(count),"results":[\#(rows)]}"#.utf8))
            }
            let found = try resolve(detail)
            precondition(found.count == 1 && found[0].webURL == apps[0].webURL && found[0].storeURL == apps[0].storeURL &&
                         found[0].price == "Free" && found[0].details == nil)
            precondition((try? resolve(detail.replacingOccurrences(of: "/jp/", with: "/us/"))) == nil)
            precondition((try? resolve(detail.replacingOccurrences(of: "97", with: "98"))) == nil)
            precondition((try? resolve(detail + "," + detail, count: 2)) == nil)
            precondition((try? resolve("", count: 0)) == nil)
            precondition((try? source.parse(Data(chart.replacingOccurrences(of: "jp", with: "ca").utf8))) == nil)
        }
        precondition((try? request.parse(data)) == nil)
        precondition((try? request.parse(Data(repeating: 32, count: CatalogQuery.maxBytes + 1))) == nil)
        print("App Finder  regional software links, metadata, limits and hostile responses passed")
    }
}
