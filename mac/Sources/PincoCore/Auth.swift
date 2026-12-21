import CryptoKit
import Foundation

/// docs/PROTOCOL.md "송신자 인증". Galaxy만 가진 P-256 키의 서명으로, 받은 메시지가 등록한 Galaxy의 것인지 확인한다.
public enum GalaxyKey {
    /// 두 화면에서 비교할 30자리 숫자. 같은 숫자가 나오는 다른 키를 만드는 일은 약 100비트 탐색이다.
    public static func fingerprint(_ spki: Data) -> String {
        let hash = Array(SHA256.hash(data: Data("pinco/1 key\0".utf8) + spki))
        return (0..<6).map { i in
            let n = hash[(i * 5)..<(i * 5 + 5)].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
            return String(format: "%05d", Int(n % 100_000))
        }.joined()
    }

    public static func isValid(_ spki: Data) -> Bool { (try? P256.Signing.PublicKey(derRepresentation: spki)) != nil }
}

/// 연결 하나의 서명 검증기. 이 연결에서 만든 nonce와 늘어나는 번호로 이전 메시지의 재사용을 막는다.
public struct Verifier {
    public let nonce: Data
    private let key: P256.Signing.PublicKey
    private var last: Int64 = 0

    public init?(spki: Data, nonce: Data = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }) {
        guard nonce.count == 32, let key = try? P256.Signing.PublicKey(derRepresentation: spki) else { return nil }
        self.key = key
        self.nonce = nonce
    }

    /// 형식: 0x01, 서명 길이(u8), DER 서명, JSON. 서명이나 번호가 맞지 않으면 nil.
    public mutating func open(_ message: Data) -> Inbound? {
        let bytes = [UInt8](message)
        guard bytes.count > 2, bytes[0] == 1, bytes.count > 2 + Int(bytes[1]) else { return nil }
        let split = 2 + Int(bytes[1])
        let json = Data(bytes[split...])
        guard let signature = try? P256.Signing.ECDSASignature(derRepresentation: Data(bytes[2..<split])),
              key.isValidSignature(signature, for: Data("pinco/1 galaxy>mac\0".utf8) + nonce + json),
              let n = Inbound.number(json), n > last, let inbound = Inbound(json)
        else { return nil }
        if case .hello = inbound { return nil }
        last = n
        return inbound
    }
}
