// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

// Queries and thumbnails share connections, but not credentials or a disk
// cache. Enforce the size bound during transfer, even for a compressed or
// chunked response. The URLSession delegate queue serializes callbacks.
private final class PublicDownload: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private static let receiver = PublicDownload()
    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 25
        config.httpMaximumConnectionsPerHost = 4
        return URLSession(configuration: config, delegate: receiver, delegateQueue: nil)
    }()

    // Register before resume so an immediate cancellation is also
    // delivered to the right continuation. Only callbacks update remaining.
    private final class Transfer {
        let result: AsyncThrowingStream<Data, Error>.Continuation
        var remaining: Int

        init(_ result: AsyncThrowingStream<Data, Error>.Continuation, maximum: Int) {
            self.result = result
            self.remaining = maximum
        }
    }
    private let lock = NSLock()
    private var transfers = [Int: Transfer]()

    private func transfer(for task: URLSessionTask, remove: Bool = false) -> Transfer? {
        lock.lock()
        defer { lock.unlock() }
        return remove ? transfers.removeValue(forKey: task.taskIdentifier) : transfers[task.taskIdentifier]
    }

    private func register(_ task: URLSessionTask, _ transfer: Transfer) {
        lock.lock()
        transfers[task.taskIdentifier] = transfer
        lock.unlock()
    }

    static func fetch(_ url: URL, maximum: Int) async throws -> Data {
        try Task.checkCancellation()
        let stream = AsyncThrowingStream<Data, Error> { continuation in
            let task = session.dataTask(with: url)
            receiver.register(task, Transfer(continuation, maximum: maximum))
            continuation.onTermination = { @Sendable reason in
                if case .cancelled = reason { task.cancel() }
            }
            task.resume()
        }
        var body = Data()
        for try await part in stream { body.append(part) }
        try Task.checkCancellation()
        return body
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        guard let transfer = transfer(for: dataTask) else { completionHandler(.cancel); return }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200,
              http.url == dataTask.originalRequest?.url, response.expectedContentLength <= Int64(transfer.remaining)
        else {
            transfer.result.finish(throwing: CatalogError.unavailable)
            completionHandler(.cancel)
            return
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let transfer = transfer(for: dataTask) else { return }
        guard data.count <= transfer.remaining else {
            transfer.result.finish(throwing: CatalogError.unexpectedData)
            dataTask.cancel()
            return
        }
        transfer.remaining -= data.count
        transfer.result.yield(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        transfer(for: task, remove: true)?.result.finish(throwing: error)
    }
}

extension CatalogQuery {
    func fetch() async throws -> [Listing] {
        let data = try await PublicDownload.fetch(url, maximum: Self.maxBytes)
        return try parse(data)
    }
}

extension Listing {
    func thumbnail() async throws -> Data {
        guard let url = artwork else { throw CatalogError.unexpectedData }
        return try await PublicDownload.fetch(url, maximum: 128 * 1024)
    }
}
