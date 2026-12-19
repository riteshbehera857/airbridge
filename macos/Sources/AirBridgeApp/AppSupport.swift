import Darwin
import dnssd
import Foundation
import AirBridgeCore

// MARK: - Local network address

/// Finds the LAN address a phone can reach, for embedding in the pairing QR.
enum LocalNetworkAddress {
    /// Interfaces most likely to carry the user's LAN, in preference order.
    private static let preferredInterfaces = ["en0", "en1", "bridge0"]

    static func primaryIPv4() -> String? {
        ipv4Candidates().first?.address
    }

    /// Every active, non-loopback private RFC 1918 IPv4 address, deduplicated and
    /// ordered with en0/en1/bridge0 first.
    static func allPrivateIPv4s() -> [String] {
        var seen = Set<String>()
        return ipv4Candidates()
            .map(\.address)
            .filter { LanAddressMatcher.isPrivateIPv4($0) && seen.insert($0).inserted }
    }

    private static func ipv4Candidates() -> [(name: String, address: String)] {
        var interfaceList: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&interfaceList) == 0, let first = interfaceList else {
            return []
        }
        defer { freeifaddrs(interfaceList) }

        var candidates: [(name: String, address: String)] = []
        var pointer: UnsafeMutablePointer<ifaddrs>? = first
        while let current = pointer {
            defer { pointer = current.pointee.ifa_next }
            let flags = Int32(current.pointee.ifa_flags)
            guard flags & IFF_UP == IFF_UP, flags & IFF_LOOPBACK == 0 else { continue }
            guard let address = current.pointee.ifa_addr,
                  address.pointee.sa_family == UInt8(AF_INET)
            else { continue }

            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = getnameinfo(
                address,
                socklen_t(address.pointee.sa_len),
                &host,
                socklen_t(host.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            if result == 0 {
                let address = String(
                    decoding: host.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) },
                    as: UTF8.self
                )
                candidates.append((String(cString: current.pointee.ifa_name), address))
            }
        }

        return candidates.enumerated()
            .sorted { lhs, rhs in
                let leftRank = preferredInterfaces.firstIndex(of: lhs.element.name)
                    ?? preferredInterfaces.count
                let rightRank = preferredInterfaces.firstIndex(of: rhs.element.name)
                    ?? preferredInterfaces.count
                if leftRank != rightRank { return leftRank < rightRank }
                return lhs.offset < rhs.offset
            }
            .map(\.element)
    }
}

// MARK: - Text helpers

enum TextTruncation {
    /// Truncates on scalar boundaries so the result never exceeds `maxBytes` UTF-8 bytes.
    static func utf8(_ string: String, maxBytes: Int) -> String {
        guard string.utf8.count > maxBytes else { return string }
        var result = ""
        var used = 0
        for scalar in string.unicodeScalars {
            let width = String(scalar).utf8.count
            if used + width > maxBytes { break }
            result.unicodeScalars.append(scalar)
            used += width
        }
        return result
    }
}

enum DeviceName {
    static func current() -> String {
        var raw = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        if raw.hasSuffix(".local") { raw.removeLast(".local".count) }
        raw = raw.replacingOccurrences(of: "\0", with: "")
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let bounded = TextTruncation.utf8(trimmed.isEmpty ? "Mac" : trimmed, maxBytes: 64)
        return bounded.isEmpty ? "Mac" : bounded
    }
}

enum ByteFormat {
    static func string(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }
}

// MARK: - Dropped file collection

/// Thread-safe accumulator for the asynchronous `NSItemProvider` file loads of one drop.
final class DroppedURLCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var urls: [URL] = []
    private var remaining: Int
    private let completion: @Sendable ([URL]) -> Void

    init(expected: Int, completion: @escaping @Sendable ([URL]) -> Void) {
        remaining = expected
        self.completion = completion
    }

    func append(_ url: URL?) {
        lock.lock()
        if let url { urls.append(url) }
        remaining -= 1
        let finished = remaining <= 0
        let collected = urls
        lock.unlock()
        if finished { completion(collected) }
    }
}

// MARK: - DNS-SD service resolution

enum ServiceResolverError: Error, LocalizedError, Equatable {
    case resolveFailed(Int32)
    case timeout
    case invalidResult

    var errorDescription: String? {
        switch self {
        case .resolveFailed(let code): return "Could not resolve the phone's service (error \(code))"
        case .timeout: return "Resolving the phone's service timed out"
        case .invalidResult: return "The phone's service record is invalid"
        }
    }
}

/// Resolves a browsed `_airbridge._tcp.` instance to a host and port with DNS-SD.
enum ServiceResolver {
    struct Endpoint: Equatable, Sendable {
        var host: String
        var port: UInt16
    }

    static func resolve(name: String, type: String, domain: String) async throws -> Endpoint {
        try await withCheckedThrowingContinuation { continuation in
            let resolver = ServiceResolveOperation(continuation: continuation)
            resolver.start(name: name, type: type, domain: domain)
        }
    }
}

/// One-shot DNS-SD resolve. All mutable state is confined to a private serial queue.
private final class ServiceResolveOperation: @unchecked Sendable {
    private let continuation: CheckedContinuation<ServiceResolver.Endpoint, any Error>
    private let queue = DispatchQueue(label: "dev.airbridge.dnssd.resolve")
    private var serviceRef: DNSServiceRef?
    private var source: DispatchSourceRead?
    private var finished = false

    init(continuation: CheckedContinuation<ServiceResolver.Endpoint, any Error>) {
        self.continuation = continuation
    }

    func start(name: String, type: String, domain: String) {
        queue.async { [self] in
            var ref: DNSServiceRef?
            let error = DNSServiceResolve(
                &ref,
                0,
                0,
                name,
                type,
                domain,
                serviceResolveCallback,
                Unmanaged.passUnretained(self).toOpaque()
            )
            guard error == kDNSServiceErr_NoError, let ref else {
                finish(.failure(ServiceResolverError.resolveFailed(Int32(error))))
                return
            }
            serviceRef = ref

            let descriptor = DNSServiceRefSockFD(ref)
            let source = DispatchSource.makeReadSource(fileDescriptor: descriptor, queue: queue)
            source.setEventHandler { [weak self] in
                guard let self, let ref = self.serviceRef else { return }
                let result = DNSServiceProcessResult(ref)
                if result != kDNSServiceErr_NoError {
                    self.finish(.failure(ServiceResolverError.resolveFailed(Int32(result))))
                }
            }
            self.source = source
            source.resume()

            queue.asyncAfter(deadline: .now() + 5) { [weak self] in
                self?.finish(.failure(ServiceResolverError.timeout))
            }
        }
    }

    fileprivate func finish(_ result: Result<ServiceResolver.Endpoint, any Error>) {
        guard !finished else { return }
        finished = true
        continuation.resume(with: result)
        // Run the teardown after the current DNS-SD callback returns.
        queue.async { [self] in
            source?.setEventHandler(handler: nil)
            source?.cancel()
            source = nil
            if let serviceRef {
                DNSServiceRefDeallocate(serviceRef)
            }
            serviceRef = nil
        }
    }
}

private func serviceResolveCallback(
    _ sdRef: DNSServiceRef?,
    _ flags: DNSServiceFlags,
    _ interfaceIndex: UInt32,
    _ errorCode: DNSServiceErrorType,
    _ fullname: UnsafePointer<CChar>?,
    _ hosttarget: UnsafePointer<CChar>?,
    _ port: UInt16,
    _ txtLen: UInt16,
    _ txtRecord: UnsafePointer<UInt8>?,
    _ context: UnsafeMutableRawPointer?
) {
    guard let context else { return }
    let operation = Unmanaged<ServiceResolveOperation>.fromOpaque(context).takeUnretainedValue()
    guard errorCode == kDNSServiceErr_NoError else {
        operation.finish(.failure(ServiceResolverError.resolveFailed(Int32(errorCode))))
        return
    }
    guard let hosttarget else {
        operation.finish(.failure(ServiceResolverError.invalidResult))
        return
    }
    var host = String(cString: hosttarget)
    while host.hasSuffix(".") { host.removeLast() }
    guard !host.isEmpty, port > 0 else {
        operation.finish(.failure(ServiceResolverError.invalidResult))
        return
    }
    operation.finish(.success(ServiceResolver.Endpoint(host: host, port: UInt16(bigEndian: port))))
}
