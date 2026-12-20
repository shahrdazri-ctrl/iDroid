// SPDX-License-Identifier: GPL-3.0-or-later
// A regular arm64 iPhone app's non-UI work inside the firmware, independent
// of SpringBoard. Exercise the same storage paths as the SwiftUI DevProbe.
import CoreGraphics
import ImageIO
import Darwin
import Dispatch
import Foundation
import SQLite3

private struct Record: Codable, Equatable {
    let label: String
    let samples: [Int]
}

private func failed(_ stage: String) -> Never {
    print("swiftapp failure at \(stage)")
    exit(1)
}

private actor Counter {
    private var sum = 0
    func append(_ value: Int) { sum += value }
    func result() -> Int { sum }
}

private func concurrentWork() async -> Int {
    let counter = Counter()
    await withTaskGroup(of: Void.self) { group in
        for n in 1...32 {
            group.addTask {
                if n.isMultiple(of: 4) {
                    let began = DispatchTime.now().uptimeNanoseconds
                    do { try await Task.sleep(nanoseconds: 2_000_000) }
                    catch { failed("task sleep interrupted") }
                    guard DispatchTime.now().uptimeNanoseconds >= began + 1_000_000 else { failed("early timer") }
                }
                await Task.yield()
                await counter.append(n)
            }
        }
    }
    return await counter.result()
}

private func storage(at root: URL) throws {
    let value = Record(label: "Résumé • 文件", samples: Array(0..<256))
    let bytes = try JSONEncoder().encode(value)
    let file = root.appendingPathComponent("开发.json")
    try Data("first version".utf8).write(to: file)
    try bytes.write(to: file, options: .atomic)
    let saved = try Data(contentsOf: file, options: .mappedIfSafe)
    guard try JSONDecoder().decode(Record.self, from: saved) == value else { failed("JSON") }
    let encoder = PropertyListEncoder()
    encoder.outputFormat = .binary
    let binary = try encoder.encode(value)
    guard try PropertyListDecoder().decode(Record.self, from: binary) == value else { failed("property list") }
    print("swiftapp Foundation files, JSON and binary property lists passed")
}

private func transaction(at root: URL) {
    let path = root.appendingPathComponent("sample.sqlite").path
    var db: OpaquePointer?
    guard sqlite3_open(path, &db) == SQLITE_OK else { failed("sqlite open") }
    let sql = """
    PRAGMA journal_mode=WAL;
    CREATE TABLE sample(n INTEGER);
    BEGIN IMMEDIATE;
    INSERT INTO sample VALUES (19),(23);
    COMMIT;
    BEGIN IMMEDIATE;
    DELETE FROM sample;
    ROLLBACK;
    """
    guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else { failed("sqlite transaction") }
    var journal: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA journal_mode", -1, &journal, nil) == SQLITE_OK,
          sqlite3_step(journal) == SQLITE_ROW, let mode = sqlite3_column_text(journal, 0),
          String(cString: mode).lowercased() == "wal" else { failed("WAL unavailable") }
    sqlite3_finalize(journal)
    guard sqlite3_close(db) == SQLITE_OK else { failed("sqlite close") }
    db = nil
    guard sqlite3_open(path, &db) == SQLITE_OK else { failed("sqlite reopen") }
    defer { sqlite3_close(db) }
    var statement: OpaquePointer?
    defer { sqlite3_finalize(statement) }
    guard sqlite3_prepare_v2(db, "SELECT SUM(n) FROM sample", -1, &statement, nil) == SQLITE_OK,
          sqlite3_step(statement) == SQLITE_ROW,
          sqlite3_column_int(statement, 0) == 42 else { failed("sqlite persisted value") }
    print("swiftapp SQLite commit, rollback and reopen passed")
}

private func graphics() {
    let bitmap = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
    let space = CGColorSpaceCreateDeviceRGB()
    let size = CGRect(x: 0, y: 0, width: 32, height: 24)
    guard let canvas = CGContext(data: nil, width: 32, height: 24, bitsPerComponent: 8,
                                 bytesPerRow: 128, space: space, bitmapInfo: bitmap)
    else { failed("bitmap context") }
    canvas.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
    canvas.fill(size)
    let png = NSMutableData()
    guard let image = canvas.makeImage(),
          let output = CGImageDestinationCreateWithData(png as CFMutableData, "public.png" as CFString, 1, nil)
    else { failed("PNG destination") }
    CGImageDestinationAddImage(output, image, nil)
    guard CGImageDestinationFinalize(output),
          let source = CGImageSourceCreateWithData(png as CFData, nil),
          let decoded = CGImageSourceCreateImageAtIndex(source, 0, nil),
          decoded.width == 32, decoded.height == 24 else { failed("PNG decode") }
    canvas.clear(size)
    canvas.draw(decoded, in: size)
    guard let ptr = canvas.data else { failed("bitmap pixels") }
    let bytes = ptr.assumingMemoryBound(to: UInt8.self)
    withExtendedLifetime(canvas) {
        for i in stride(from: 0, to: 32 * 24 * 4, by: 4) {
            if bytes[i] < 250 || bytes[i+1] > 5 || bytes[i+2] > 5 || bytes[i+3] != 255 {
                failed("PNG color")
            }
        }
    }
    print("swiftapp Core Graphics and PNG round trip passed")
}

@main
struct SwiftApp {
    static func main() {
        setbuf(stdout, nil)
        print("swiftapp entered")
        let fm = FileManager.default
        let root = URL(fileURLWithPath: "/tmp", isDirectory: true)
            .appendingPathComponent("swiftapp-" + UUID().uuidString, isDirectory: true)
        do {
            try fm.createDirectory(at: root, withIntermediateDirectories: false)
            defer { try? fm.removeItem(at: root) }
            try storage(at: root)
            transaction(at: root)
        } catch {
            failed("file operations, code \((error as NSError).code)")
        }

        graphics()
        let finished = DispatchSemaphore(value: 0)
        Task.detached {
            let sum = await concurrentWork()
            guard sum == 528 else { failed("actor total") }
            finished.signal()
        }
        guard finished.wait(timeout: .now() + 20) == .success else { failed("async timeout") }
        print("swiftapp task group, timer and actor passed")
        print("done")
    }
}
