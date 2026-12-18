import XCTest
@testable import PincoCore

final class FrameTests: XCTestCase {
    func roundTrip(_ text: String, mtuValue: Int) -> String? {
        var r = Reassembler()
        var out: Data?
        for f in Frame.split(Data(text.utf8), msgId: 7, maxValueLength: mtuValue)! { out = r.accept(f) ?? out }
        return out.flatMap(strictUTF8)
    }

    func testSingleChunk() {
        XCTAssertEqual(Frame.split(Data("hi".utf8), msgId: 1, maxValueLength: 182)!.count, 1)
        XCTAssertEqual(roundTrip("hi", mtuValue: 182), "hi")
    }

    func testMinMtuSplitsMultibyteSafely() {
        let s = "안녕하세요 🙂"
        XCTAssertGreaterThan(Frame.split(Data(s.utf8), msgId: 1, maxValueLength: 20)!.count, 1)
        XCTAssertEqual(roundTrip(s, mtuValue: 20), s)
    }

    func testLimit() {
        XCTAssertNotNil(roundTrip(String(repeating: "a", count: 4096), mtuValue: 512))
        XCTAssertNil(Frame.split(Data(count: 4097), msgId: 1, maxValueLength: 512))
    }

    func testValueCappedAt512() {
        XCTAssertEqual(Frame.split(Data(count: 1000), msgId: 1, maxValueLength: 9999)!.first!.count, 512)
    }

    func testValueOver512Rejected() {
        var r = Reassembler()
        let ok = Frame.split(Data(count: 504), msgId: 1, maxValueLength: 512)!
        XCTAssertEqual(ok[0].count, 512)
        XCTAssertNotNil(r.accept(ok[0]))
        var big = ok[0]; big.append(0)  // 513바이트 단일 조각
        XCTAssertNil(r.accept(big))
    }

    func testBadIndexDropped() {
        var f = Frame.split(Data("abc".utf8), msgId: 1, maxValueLength: 9)!  // 1B payload -> 3 chunks
        f[0][5] = 3  // index == count
        var r = Reassembler()
        XCTAssertNil(r.accept(f[0]))
        XCTAssertNil(r.accept(f[1]))  // no partial started
    }

    func testDuplicateAndOutOfOrderDropped() {
        let f = Frame.split(Data("abc".utf8), msgId: 1, maxValueLength: 9)!
        var r = Reassembler()
        _ = r.accept(f[0]); _ = r.accept(f[1])
        XCTAssertNil(r.accept(f[1]))  // duplicate -> dropped
        XCTAssertNil(r.accept(f[2]))  // partial gone
    }

    func testNewIndexZeroReplacesPartial() {
        let a = Frame.split(Data("abc".utf8), msgId: 1, maxValueLength: 9)!
        let b = Frame.split(Data("xy".utf8), msgId: 2, maxValueLength: 9)!
        var r = Reassembler()
        _ = r.accept(a[0]); _ = r.accept(a[1])  // disconnect-like abandon
        XCTAssertNil(r.accept(b[0]))
        XCTAssertEqual(r.accept(b[1]).flatMap(strictUTF8), "xy")
    }

    func testTimeoutFromLastChunk() {
        let f = Frame.split(Data("abc".utf8), msgId: 1, maxValueLength: 9)!
        var r = Reassembler()
        _ = r.accept(f[0], now: 100)
        XCTAssertNil(r.accept(f[1], now: 105))  // 5초 공백 → 폐기
        XCTAssertNil(r.accept(f[2], now: 105))

        _ = r.accept(f[0], now: 200)
        _ = r.accept(f[1], now: 204)
        XCTAssertEqual(r.accept(f[2], now: 208), Data("abc".utf8))  // 총 8초라도 공백이 5초 미만이면 완성
    }

    func testStrictUTF8RejectsInvalid() {
        XCTAssertNil(strictUTF8(Data([0xED, 0x95])))  // truncated 한
    }
}
