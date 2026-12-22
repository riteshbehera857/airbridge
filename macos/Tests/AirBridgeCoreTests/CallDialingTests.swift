import Foundation
import Testing
@testable import AirBridgeCore

@Suite("Click-to-call")
struct CallDialingTests {
    @Test("Normalizer matches the shared vectors")
    func normalizeVectors() throws {
        let file = try TestSupport.loadJSON(PhoneNumberVectorFile.self, named: "phone_numbers.json")
        #expect(!file.normalize.isEmpty)
        for testCase in file.normalize {
            #expect(PhoneNumberNormalizer.normalize(testCase.input) == testCase.expected, "\(testCase.name)")
        }
    }

    @Test("Dialing status records the dialed number")
    func dialing() {
        var coordinator = CallDialCoordinator()
        let id = UUID()
        let payload = coordinator.begin(number: "+15550199", requestId: id)
        #expect(payload == CallDialPayload(requestId: id, number: "+15550199"))
        #expect(coordinator.handle(CallDialStatusPayload(requestId: id, status: .dialing)) == .dialing(number: "+15550199"))
        #expect(coordinator.pending == nil)
        #expect(coordinator.dialedNumber == "+15550199")
        coordinator.callStateChanged(.active)
        #expect(coordinator.dialedNumber == "+15550199")
        coordinator.callStateChanged(.ended)
        #expect(coordinator.dialedNumber == nil)

        // The dialed call never started, then someone else calls.
        _ = coordinator.begin(number: "+15550199", requestId: id)
        _ = coordinator.handle(CallDialStatusPayload(requestId: id, status: .dialing))
        coordinator.callStateChanged(.ringing)
        #expect(coordinator.dialedNumber == nil)
    }

    @Test("Refusals, foreign ids and timeouts")
    func refusalsAndTimeouts() {
        for status in CallDialStatus.allCases where status != .dialing {
            var coordinator = CallDialCoordinator()
            let id = UUID()
            _ = coordinator.begin(number: "5550199", requestId: id)
            #expect(coordinator.handle(CallDialStatusPayload(requestId: UUID(), status: status)) == nil)
            #expect(coordinator.handle(CallDialStatusPayload(requestId: id, status: status)) == .refused(status))
            #expect(coordinator.dialedNumber == nil)
            #expect(coordinator.timeoutElapsed(requestId: id) == nil)
        }
        var coordinator = CallDialCoordinator()
        let first = UUID(), second = UUID()
        _ = coordinator.begin(number: "5550199", requestId: first)
        _ = coordinator.begin(number: "5550100", requestId: second)
        #expect(coordinator.timeoutElapsed(requestId: first) == nil)
        #expect(coordinator.timeoutElapsed(requestId: second) == .noResponse)
        #expect(coordinator.pending == nil)
    }

    @Test("Missed-call tracker dedupes and caps ids")
    func tracker() throws {
        var tracker = MissedCallTracker()
        #expect(tracker.request() == MissedCallsRequestPayload(since: 0))
        #expect(true == tracker.accept(MissedCallPayload(id: "1", at: 200)))
        #expect(false == tracker.accept(MissedCallPayload(id: "1", at: 200)))
        #expect(true == tracker.accept(MissedCallPayload(id: "2", at: 100)))
        #expect(tracker.request() == MissedCallsRequestPayload(since: 200))
        for index in 3...60 { _ = tracker.accept(MissedCallPayload(id: "\(index)", at: Int64(index))) }
        #expect(tracker.shownIds.count == MissedCallTracker.maxIds)
        #expect(!tracker.shownIds.contains("1"))
        let restored = try JSONDecoder().decode(MissedCallTracker.self, from: JSONEncoder().encode(tracker))
        #expect(restored == tracker)
    }
}
