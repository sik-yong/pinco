import XCTest
@testable import PincoCore

final class MessageTests: XCTestCase {
    func parse(_ s: String) -> Inbound? { Inbound(Data(s.utf8)) }

    func testValid() {
        XCTAssertEqual(parse(#"{"v":1,"t":"HELLO","ts":1797559200000,"app":"0.1"}"#), .hello(app: "0.1", relink: false, key: nil))
        XCTAssertEqual(parse(#"{"v":1,"t":"HELLO","ts":1,"app":"x","relink":true}"#), .hello(app: "x", relink: true, key: nil))
        let key = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEJ0cO822bzgZz6ohSSetMUqoqQ8epco8f8nElP0X8JMaD7UoFv44TC3z8Z4aFayYnY3yqC+uFtuuWbN+aPkf/JQ=="
        XCTAssertEqual(parse(#"{"v":1,"t":"HELLO","ts":1,"app":"x","key":"\#(key)"}"#),
                       .hello(app: "x", relink: false, key: Data(base64Encoded: key)))
        for bad in [#""""#, #""AAAA""#, "1", "null"] {
            XCTAssertNil(parse(#"{"v":1,"t":"HELLO","ts":1,"app":"x","key":\#(bad)}"#), bad)
        }
        XCTAssertNil(parse(#"{"v":1,"t":"HELLO","ts":1,"app":"x","relink":1}"#))
        XCTAssertEqual(parse(#"{"v":1,"t":"DUMMY","ts":1797559200000,"seq":7,"body":"한🙂"}"#),
                       .dummy(seq: 7, ts: 1797559200000, body: "한🙂"))
    }

    func testNotify() {
        XCTAssertEqual(parse(#"{"v":1,"t":"NOTIFY","ts":1,"app":"메시지","title":"","body":"줄\n🙂"}"#),
                       .notify(app: "메시지", title: "", body: "줄\n🙂"))
        XCTAssertNil(parse(#"{"v":1,"t":"NOTIFY","ts":1,"app":"","title":"a","body":"b"}"#))
        XCTAssertNil(parse(#"{"v":1,"t":"NOTIFY","ts":1,"app":"a","title":"b"}"#))
        XCTAssertEqual(parse(#"{"v":1,"t":"READY","ts":1,"missed":3}"#), .ready(missed: 3))
        for bad in ["0", "-1", "true", "1.5", "99999999999"] {
            XCTAssertNil(parse(#"{"v":1,"t":"READY","ts":1,"missed":\#(bad)}"#), bad)
        }
    }

    func testBoolAndFloatAreNotIntegers() {
        XCTAssertNil(parse(#"{"v":true,"t":"HELLO","ts":1,"app":"x"}"#))
        XCTAssertNil(parse(#"{"v":1,"t":"DUMMY","ts":1,"seq":true,"body":""}"#))
        XCTAssertNil(parse(#"{"v":1,"t":"DUMMY","ts":1.5,"seq":1,"body":""}"#))
    }

    func testTimestampRange() {
        for ts in ["-9223372036854775808", "9223372036854775807", "18446744073709551615", "-1", "253402300800000"] {
            XCTAssertNil(parse(#"{"v":1,"t":"DUMMY","ts":\#(ts),"seq":1,"body":""}"#), ts)
        }
    }

    func testMissingFields() {
        XCTAssertNil(parse(#"{"v":1,"t":"HELLO","ts":1}"#))
        XCTAssertNil(parse(#"{"v":1,"t":"HELLO","app":"x"}"#))
        XCTAssertNil(parse(#"{"v":1,"t":"DUMMY","ts":1,"seq":1}"#))
    }

    func testPercentileNearestRank() {
        var b = Batch(expected: 10)
        XCTAssertNil(b.percentile(50))
        for i in 1...9 { b.record(seq: Int64(i), latencyMs: 10) }
        b.record(seq: 10, latencyMs: 900)
        XCTAssertEqual(b.percentile(50), 10)
        XCTAssertEqual(b.percentile(95), 900)  // 10건 중 늦은 1건이 드러나야 한다

        var h = Batch(expected: 100)
        for i in 1...100 { h.record(seq: Int64(i), latencyMs: Int64(i)) }
        XCTAssertEqual(h.percentile(50), 50)
        XCTAssertEqual(h.percentile(95), 95)
    }

    func testDuplicateNotCounted() {
        var b = Batch(expected: 2)
        b.record(seq: 1, latencyMs: 1); b.record(seq: 1, latencyMs: 99)
        XCTAssertEqual([b.received, b.duplicates, b.missing], [1, 1, 1])
        XCTAssertEqual(b.percentile(100), 1)
    }
}
