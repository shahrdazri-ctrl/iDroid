// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI

@main
struct AppFinder: App {
    var body: some Scene {
        WindowGroup {
            BrowseView()
                .tint(.indigo)
        }
    }
}

// Only keep the two public charts for this region in memory. Don't keep
// search history. A new request cancels the previous view task.
private struct BrowseView: View {
    @State private var region = CatalogQuery.initialRegion(Locale.current.region?.identifier)
    @State private var chooseRegion = false
    @State private var section = CatalogQuery.Section.free
    @State private var draft = ""
    @State private var search = ""
    @State private var refresh = 0
    @State private var state = Page.waiting
    @State private var charts = [CatalogQuery: (Date, [Listing])]()
    @FocusState private var typing: Bool

    private enum Page {
        case waiting, start, results([Listing]), failed(String)
    }

    private struct Request: Hashable {
        let section: CatalogQuery.Section
        let region: String
        let search: String
        let refresh: Int
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("Browse", selection: $section) {
                    ForEach(CatalogQuery.Section.allCases, id: \.self) { page in
                        Text(page.rawValue).tag(page)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)
                .padding(.vertical, 10)
                if section == .search { searchField }
                Divider()
                content
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .navigationTitle("App Finder")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button { chooseRegion = true } label: {
                        Label(region, systemImage: "globe").labelStyle(.titleAndIcon)
                    }.accessibilityLabel("Catalog region, \(region)")
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    NavigationLink("Web") { WebCatalog(region: region) }
                        .accessibilityLabel("Browse Apple’s website")
                    Button { reload() } label: {
                        Label("Refresh", systemImage: "arrow.clockwise")
                    }.disabled(section == .search && search.isEmpty)
                }
            }
            .sheet(isPresented: $chooseRegion) { RegionPicker(selected: $region) }
            .onChange(of: region) { _ in charts.removeAll() }
            .onChange(of: section) { _ in
                typing = false
                draft = ""
                search = ""
            }
            .task(id: Request(section: section, region: region, search: search, refresh: refresh)) {
                await load()
            }
        }
    }

    private var searchField: some View {
        HStack {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
            TextField("App name", text: $draft)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.search)
                .focused($typing)
                .onSubmit { submit(draft) }
                .onChange(of: draft) { text in
                    if text != search { search = "" }
                }
            if !draft.isEmpty {
                Button { draft = ""; search = "" } label: {
                    Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                }.accessibilityLabel("Clear search")
            }
            Button("Find") { submit(draft) }
                .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .padding(.horizontal, 12)
        .frame(minHeight: 46)
        .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
        .padding(.horizontal)
        .padding(.bottom, 12)
    }

    private func submit(_ text: String) {
        typing = false
        draft = text
        search = text
        refresh += 1
    }

    private func reload() {
        charts.removeAll()
        refresh += 1
    }

    @ViewBuilder private var content: some View {
        switch state {
        case .waiting:
            ProgressView("Loading apps…")
        case .start:
            List {
                Section {
                    ForEach(["TestFlight", "GarageBand"], id: \.self) { name in
                        Button { submit(name) } label: {
                            Label(name, systemImage: "magnifyingglass")
                                .frame(maxWidth: .infinity, minHeight: 38, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                    }
                } header: {
                    Text("Quick searches")
                } footer: {
                    Text("Search sends the app name and region to Apple. Open invitations from your browser or S23 Lab.")
                }
            }.listStyle(.insetGrouped)
        case .results(let rows) where rows.isEmpty:
            notice("No matching iPhone apps", "Try another name or region.", retry: false)
        case .failed(let description):
            notice("Couldn’t load apps", description, retry: true)
        case .results(let rows):
            List {
                Section {
                    ForEach(Array(rows.enumerated()), id: \.element.id) { index, entry in
                        NavigationLink {
                            ListingView(summary: entry)
                        } label: {
                            HStack(spacing: 11) {
                                if section != .search {
                                    Text(String(index + 1)).monospacedDigit()
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.secondary)
                                        .frame(minWidth: 20, alignment: .trailing)
                                }
                                Artwork(entry: entry, side: 50)
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(entry.name).font(.headline).lineLimit(2)
                                    Text(entry.developer).font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
                                }
                                if let price = entry.price {
                                    Spacer(minLength: 0)
                                    Text(price).font(.footnote.weight(.semibold)).foregroundStyle(.indigo)
                                }
                            }.padding(.vertical, 4)
                        }
                    }
                } footer: {
                    Text("Public iPhone listings from Apple. Check price and availability in the App Store.")
                        .padding(.vertical, 8)
                }
            }.listStyle(.plain)
        }
    }

    private func notice(_ title: String, _ message: String, retry: Bool) -> some View {
        VStack(spacing: 12) {
            Image(systemName: "magnifyingglass").font(.largeTitle).foregroundStyle(.secondary)
            Text(title).font(.headline)
            Text(message).foregroundStyle(.secondary).multilineTextAlignment(.center)
            if retry { Button("Try Again") { reload() }.buttonStyle(.bordered) }
        }.padding()
    }

    @MainActor private func load() async {
        guard !Task.isCancelled else { return }
        if section == .search && search.isEmpty {
            state = .start
            return
        }
        do {
            let query = try CatalogQuery(section, region: region, term: search)
            if let previous = charts[query], Date() < previous.0 {
                state = .results(previous.1)
                return
            }
            state = .waiting
            let entries = try await query.fetch()
            try Task.checkCancellation()
            if query.section != .search { charts[query] = (Date().addingTimeInterval(180), entries) }
            state = .results(entries)
        } catch CatalogError.invalidSearch {
            state = .failed("Enter an app name of up to 100 characters. Leave out links and invitation codes.")
        } catch {
            if !Task.isCancelled { state = .failed("Check your connection or choose another region.") }
        }
    }
}

// Keep the region and destination visible at larger text sizes. Closing
// a Safari sheet returns to the same list, so the other sections stay
// one tap away without a second menu over the chart or search keyboard.
private struct WebCatalog: View {
    let region: String
    @State private var selection: CatalogQuery.WebPage?

    private func symbol(for page: CatalogQuery.WebPage) -> String {
        switch page {
        case .today: return "newspaper"
        case .apps: return "square.grid.2x2"
        case .games: return "gamecontroller"
        }
    }

    var body: some View {
        List {
            Section {
                ForEach(CatalogQuery.WebPage.allCases) { page in
                    Button { selection = page } label: {
                        HStack(spacing: 16) {
                            Image(systemName: symbol(for: page)).frame(width: 28)
                            Text(page.rawValue).font(.headline).foregroundStyle(.primary)
                            Spacer()
                            Image(systemName: "safari").foregroundStyle(.secondary)
                        }
                        .frame(minHeight: 42)
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel(Text(page.rawValue))
                    .accessibilityHint("Opens Apple’s website in Safari")
                }
            } header: {
                Text(Locale.current.localizedString(forRegionCode: region) ?? region)
            } footer: {
                Text("Opens apps.apple.com in Safari. Choose a different catalog region in App Finder.")
            }
        }
        .navigationTitle("iPhone Catalog")
        .sheet(item: $selection) { page in
            if let url = page.url(region: region) {
                WebListing(url: url).ignoresSafeArea()
            } else {
                Text("Choose a catalog region to open Apple’s website.").padding()
            }
        }
    }
}

private struct RegionPicker: View {
    @Environment(\.dismiss) private var dismiss
    @Binding var selected: String
    @State private var filter = ""

    private static let countries = CatalogQuery.regions.map { code in
        (code: code, name: Locale.current.localizedString(forRegionCode: code) ?? code)
    }.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }

    var body: some View {
        NavigationStack {
            List(Self.countries.filter {
                filter.isEmpty || $0.name.localizedCaseInsensitiveContains(filter) ||
                    $0.code.localizedCaseInsensitiveContains(filter)
            }, id: \.code) { country in
                Button {
                    selected = country.code
                    dismiss()
                } label: {
                    HStack {
                        Text(country.name).foregroundStyle(.primary)
                        Spacer()
                        if country.code == selected { Image(systemName: "checkmark") }
                        Text(country.code).font(.subheadline).foregroundStyle(.secondary)
                    }.frame(minHeight: 34)
                }
            }
            .searchable(text: $filter, prompt: "Country or code")
            .navigationTitle("Catalog Region")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
    }
}
