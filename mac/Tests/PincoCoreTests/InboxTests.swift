import XCTest
@testable import PincoCore

final class InboxTests: XCTestCase {
    private let t0 = ContinuousClock.now
    private func at(_ s: Int) -> Inbox.Instant { t0 + .seconds(s) }
    private func filled(_ n: Int) -> Inbox {
        var box = Inbox()
        for i in 0..<n { box.add(id: "\(i)", app: "앱", title: "제목", body: "본문 \(i)", now: at(i)) }
        return box
    }

    func testOpenedExpiresFiveMinutesAfterFirstOpenOnly() {
        var box = filled(1)
        XCTAssertEqual(box.open("0", now: at(3599))?.body, "본문 0")  // 1시간 직전에 열어도 5분은 보인다
        XCTAssertEqual(box.open("0", now: at(3898))?.expires, at(3899))  // 다시 열어도 그대로
        XCTAssertNil(box.open("0", now: at(3899)))
        XCTAssertTrue(box.items.isEmpty)
        XCTAssertNil(box.nextExpiry)
    }

    func testUnopenedExpiresAfterOneHour() {
        var box = filled(2)
        XCTAssertEqual(box.nextExpiry, at(3600))
        box.purge(at(3600))
        XCTAssertEqual(box.items.map(\.id), ["1"])
    }

    func testLimitRemovesOldestUnopenedFirst() {
        var box = filled(20)
        _ = box.open("0", now: at(20))
        box.add(id: "new", app: "", title: "", body: "", now: at(21))
        XCTAssertEqual(box.items.count, 20)
        XCTAssertEqual(box.items.prefix(2).map(\.id), ["0", "2"])
    }

    func testLimitKeepsNewItemWhenAllOpened() {
        var box = filled(20)
        for i in (0..<20).reversed() { _ = box.open("\(i)", now: at(40 - i)) }  // 19를 가장 먼저 열었다
        box.add(id: "new", app: "", title: "", body: "", now: at(50))
        XCTAssertEqual(box.items.count, 20)
        XCTAssertFalse(box.items.contains { $0.id == "19" })
        XCTAssertEqual(box.items.last?.id, "new")
    }
}
