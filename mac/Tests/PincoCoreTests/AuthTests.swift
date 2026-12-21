import CryptoKit
import XCTest
@testable import PincoCore

/// Java(JCA)로 만든 고정 벡터. Android의 SigningKey와 같은 형식이며 nonce는 00 01 … 1f다.
final class AuthTests: XCTestCase {
    let key = Data(base64Encoded: "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEJ0cO822bzgZz6ohSSetMUqoqQ8epco8f8nElP0X8JMaD7UoFv44TC3z8Z4aFayYnY3yqC+uFtuuWbN+aPkf/JQ==")!
    let nonce = Data(0..<32)
    let ready = Data(base64Encoded: "AUYwRAIgf4Zjuhc2uab9iMV2Me0NtxopAV0tm5B0+4AywmpbdxUCIBxZRD3Ym4emtflzWmEB2XI4oU8Tsi1E+RJde+CwBUsceyJ2IjoxLCJ0IjoiUkVBRFkiLCJ0cyI6MSwibWlzc2VkIjoyLCJuIjoxfQ==")!
    let notify = Data(base64Encoded: "AUgwRgIhAJXdYMr4lTHiC1Vtc7HgWqMUs1dquWpUPFkcCcZUWEO3AiEAi7X1kMuuM+9KhW1klcHG5fmITVIbbqmYR9enwzBHnAx7InYiOjEsInQiOiJOT1RJRlkiLCJ0cyI6MSwiYXBwIjoi66mU7Iuc7KeAIiwidGl0bGUiOiIiLCJib2R5Ijoi7ZWc8J+ZgiIsIm4iOjN9")!
    let hello = Data(base64Encoded: "AUYwRAIgTDtIBTDGXi748Y3K1uPo9RA9Njwz8MwuOw+bQGvzZxwCIFbDfRuUqpASeLmXwn/xE5ASVxI4EJtTSa2ilbt8wRgmeyJ2IjoxLCJ0IjoiSEVMTE8iLCJ0cyI6MSwiYXBwIjoieCIsIm4iOjR9")!

    func testFingerprint() {
        XCTAssertEqual(GalaxyKey.fingerprint(key), "128016166543617533127794966187")
        XCTAssertFalse(GalaxyKey.isValid(key.dropLast()))
    }

    func testAcceptsInOrderAndRejectsReplay() {
        var v = Verifier(spki: key, nonce: nonce)!
        XCTAssertEqual(v.open(ready), .ready(missed: 2))
        XCTAssertNil(v.open(ready))
        XCTAssertEqual(v.open(notify), .notify(app: "메시지", title: "", body: "한🙂"))
        XCTAssertNil(v.open(ready))
    }

    func testRejectsForgery() {
        let other = P256.Signing.PrivateKey().publicKey.derRepresentation
        var wrongKey = Verifier(spki: other, nonce: nonce)!
        var otherLink = Verifier(spki: key)!  // 다른 연결의 nonce
        XCTAssertNil(wrongKey.open(ready))
        XCTAssertNil(otherLink.open(ready))
        var v = Verifier(spki: key, nonce: nonce)!
        XCTAssertNil(v.open(hello), "서명했더라도 HELLO로 돌아갈 수 없다")
        XCTAssertNil(v.open(Data(ready[(2 + Int(ready[1]))...])), "서명 없는 JSON")
        for i in ready.indices {
            var bad = ready
            bad[i] ^= 1
            XCTAssertNil(v.open(bad), "\(i)번째 바이트 변조")
        }
        for n in 0..<ready.count { XCTAssertNil(v.open(ready.prefix(n))) }
        XCTAssertEqual(v.open(ready), .ready(missed: 2), "거절한 메시지는 번호를 쓰지 않는다")
        XCTAssertNil(Verifier(spki: key, nonce: Data(count: 31)))
    }
}
