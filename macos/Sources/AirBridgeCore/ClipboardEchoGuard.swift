import Foundation

/// Bounded, time-limited set of clipboard hashes used to suppress echo loops
/// (PROTOCOL §8.1). The clock is injectable so the TTL window is deterministic in tests.
public final class ClipboardEchoGuard: @unchecked Sendable {
    public struct Configuration: Equatable, Sendable {
        public var ttl: TimeInterval
        public var capacity: Int

        public init(ttl: TimeInterval = 5, capacity: Int = 64) {
            self.ttl = ttl
            self.capacity = max(1, capacity)
        }
    }

    private struct Entry {
        var hash: String
        var recordedAt: Date
    }

    public let configuration: Configuration
    private let clock: @Sendable () -> Date
    private let lock = NSLock()
    private var entries: [Entry] = []

    public init(
        ttl: TimeInterval = 5,
        capacity: Int = 64,
        clock: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.configuration = Configuration(ttl: ttl, capacity: capacity)
        self.clock = clock
    }

    public var count: Int {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
        return entries.count
    }

    /// Records clipboard text that was just written locally or remotely.
    @discardableResult
    public func record(_ text: String) -> String {
        let hash = SHA256Hash.hex(text)
        record(hash: hash)
        return hash
    }

    public func record(hash: String) {
        lock.lock()
        defer { lock.unlock() }
        let now = clock()
        pruneLocked(now: now)
        entries.removeAll { $0.hash == hash }
        entries.append(Entry(hash: hash, recordedAt: now))
        if entries.count > configuration.capacity {
            entries.removeFirst(entries.count - configuration.capacity)
        }
    }

    /// True when this text was written by the peer within the TTL window and must not be re-sent.
    public func shouldSuppress(_ text: String) -> Bool {
        shouldSuppress(hash: SHA256Hash.hex(text))
    }

    public func shouldSuppress(hash: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
        return entries.contains { $0.hash == hash }
    }

    public func contains(hash: String) -> Bool {
        shouldSuppress(hash: hash)
    }

    public func prune() {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
    }

    public func reset() {
        lock.lock()
        defer { lock.unlock() }
        entries.removeAll()
    }

    private func pruneLocked(now: Date) {
        let cutoff = now.addingTimeInterval(-configuration.ttl)
        entries.removeAll { $0.recordedAt <= cutoff }
    }
}
