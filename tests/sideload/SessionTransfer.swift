// SPDX-License-Identifier: GPL-3.0-or-later
// Control for the disposable guest's native file transfer path. Both
// sessions request the same small, public JSON document from Apple.
// There is no application binary, login, purchase or installation here.
#if IDROID_SESSION_TEST
import Foundation

// All mutable state belongs to the session's serial delegate queue.
private final class TransferCheck: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    static let address = URL(string: "https://itunes.apple.com/lookup?entity=software&id=899247664&country=us")!
    static let limit: Int64 = 65536
    let name: String
    private var progress = false
    private var responseOK = false
    private var fileOK = false
    private var recordOK = false
    private var finished = false
    private var tooLarge = false

    init(_ name: String) {
        self.name = name
    }

    static func start(background: Bool) {
        let name = background ? "transfer-background" : "transfer-foreground"
        let config: URLSessionConfiguration = background
            ? .background(withIdentifier: "dev.idroid.tests.developer.transfer") : .ephemeral
        if background {
            config.isDiscretionary = false
            config.sessionSendsLaunchEvents = false
        }
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 12
        config.timeoutIntervalForResource = 30
        let session = URLSession(configuration: config, delegate: TransferCheck(name), delegateQueue: nil)
        var request = URLRequest(url: address)
        request.setValue("iDroid", forHTTPHeaderField: "User-Agent")
        let task = session.downloadTask(with: request)
        task.resume()
        // Background requests can wait for connectivity even after the
        // request timeout. Bound that wait independently of the callbacks.
        DispatchQueue.global().asyncAfter(deadline: .now() + 35) { [weak session] in
            session?.invalidateAndCancel()
        }
        session.finishTasksAndInvalidate()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        // The system handles redirects itself for a background session.
        // In either path only the exact original destination can pass.
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didWriteData bytesWritten: Int64, totalBytesWritten: Int64,
                    totalBytesExpectedToWrite: Int64) {
        progress = progress || bytesWritten > 0
        if totalBytesWritten > Self.limit || totalBytesExpectedToWrite > Self.limit {
            tooLarge = true
            downloadTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didFinishDownloadingTo location: URL) {
        guard !tooLarge, let http = downloadTask.response as? HTTPURLResponse,
              http.statusCode == 200, http.url == Self.address else { return }
        responseOK = true
        // Read only the temporary file provided by URLSession during
        // this callback. Leave disposal to the system.
        guard location.isFileURL, let info = try? location.resourceValues(
            forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
              info.isRegularFile == true, info.isSymbolicLink != true,
              let size = info.fileSize, size > 0, size <= Int(Self.limit),
              let file = try? FileHandle(forReadingFrom: location) else { return }
        defer { try? file.close() }
        guard let data = try? file.read(upToCount: Int(Self.limit) + 1), data.count == size else { return }
        fileOK = true
        struct Response: Decodable {
            struct Item: Decodable {
                let trackId: Int
                let bundleId: String
                let price: Double
            }
            let results: [Item]
        }
        guard let response = try? JSONDecoder().decode(Response.self, from: data),
              response.results.count == 1, let item = response.results.first else { return }
        recordOK = item.trackId == 899247664 && item.bundleId == "com.apple.TestFlight" && item.price == 0
    }

    private func finish(_ error: Error?) {
        if finished { return }
        finished = true
        let code = (error as? URLError)?.code
        // Publish only fixed flags. No path, URL, content or error text.
        sessionResult(name, [progress, responseOK, fileOK, recordOK, error == nil, tooLarge,
                             code == .timedOut, code == .cancelled, code == .notConnectedToInternet,
                             code == .cannotFindHost || code == .dnsLookupFailed,
                             code == .cannotConnectToHost || code == .networkConnectionLost,
                             code == .secureConnectionFailed || code == .serverCertificateUntrusted,
                             code == .backgroundSessionWasDisconnected,
                             code == .backgroundSessionInUseByAnotherProcess ||
                                 code == .backgroundSessionRequiresSharedContainer,
                             code == .cannotCreateFile || code == .cannotOpenFile ||
                                 code == .cannotWriteToFile || code == .cannotMoveFile])
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        finish(error)
    }
    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        if !finished { finish(error ?? URLError(.unknown)) }
    }
}

// A host-side, single-use marker opts in only after DevProbe has reached
// the foreground. Other runs do not create a session or contact Apple here.
func awaitTransferCheck() async {
    let files = FileManager.default
    guard let docs = files.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
    let marker = docs.appendingPathComponent("DevProbe-transfer-request")
    for _ in 0..<120 {
        guard !Task.isCancelled else { return }
        if files.fileExists(atPath: marker.path) {
            guard (try? files.removeItem(at: marker)) != nil else { return }
            TransferCheck.start(background: false)
            TransferCheck.start(background: true)
            return
        }
        try? await Task.sleep(nanoseconds: 1_000_000_000)
    }
}
#endif
