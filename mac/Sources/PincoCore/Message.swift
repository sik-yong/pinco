import Foundation

/// Galaxy→Mac 메시지. 필수 필드가 하나라도 없거나 형식·범위가 틀리면 nil.
public enum Inbound: Equatable {
    /// relink: Galaxy가 이 링크에서 서비스를 다시 등록했으니 연결을 한 번 새로 맺어 달라는 요청.
    /// key: Galaxy가 등록 중일 때 보내는 공개키(SPKI DER). HELLO는 서명이 없으므로 이것만으로 상대를 믿지 않는다.
    case hello(app: String, relink: Bool, key: Data?)
    /// 상대 확인이 끝났다는 첫 서명 메시지. missed: 연결이 없거나 밀려서 Galaxy가 보내지 못한 알림 수. 내용은 오지 않는다.
    case ready(missed: Int)
    case notify(app: String, title: String, body: String)
    case dummy(seq: Int64, ts: Int64, body: String)

    /// epoch ms 허용 범위(1970~9999년). 이 안에서는 시각끼리 빼도 overflow가 없다.
    static let timeRange: ClosedRange<Int64> = 0...253_402_300_799_999

    public init?(_ data: Data) {
        guard strictUTF8(data) != nil,
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              integer(obj["v"]) == 1,
              let ts = integer(obj["ts"]), Self.timeRange.contains(ts)
        else { return nil }
        switch obj["t"] as? String {
        case "HELLO":
            guard let app = obj["app"] as? String else { return nil }
            var relink = false
            if let value = obj["relink"] {
                guard CFGetTypeID(value as CFTypeRef) == CFBooleanGetTypeID(), let flag = value as? Bool else { return nil }
                relink = flag
            }
            var key: Data?
            if let value = obj["key"] {
                guard let text = value as? String, let spki = Data(base64Encoded: text), GalaxyKey.isValid(spki) else { return nil }
                key = spki
            }
            self = .hello(app: app, relink: relink, key: key)
        case "READY":
            var missed = 0
            if let value = obj["missed"] {
                guard let n = integer(value), (1...Int64(Int32.max)).contains(n) else { return nil }
                missed = Int(n)
            }
            self = .ready(missed: missed)
        case "NOTIFY":
            guard let app = obj["app"] as? String, !app.isEmpty,
                  let title = obj["title"] as? String, let body = obj["body"] as? String else { return nil }
            self = .notify(app: app, title: title, body: body)
        case "DUMMY":
            guard let seq = integer(obj["seq"]), seq >= 1, let body = obj["body"] as? String else { return nil }
            self = .dummy(seq: seq, ts: ts, body: body)
        default:
            return nil
        }
    }

    /// 서명 메시지의 번호 `n`. 연결마다 1부터 늘어난다.
    static func number(_ data: Data) -> Int64? {
        integer((try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["n"])
    }
}

/// JSON 정수만 받는다. Foundation은 true를 1로 바꿔 주므로 Bool과 실수는 따로 걸러낸다.
private func integer(_ value: Any?) -> Int64? {
    guard let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(), !CFNumberIsFloatType(n)
    else { return nil }
    return n as? Int64
}

/// 시험 배치 하나의 수신 통계. 지연에는 두 기기의 시계 차이가 포함된다.
public struct Batch {
    public let expected: Int
    public var finished = false
    private var seqs = Set<Int64>()
    public private(set) var duplicates = 0
    private var latencies: [Int64] = []

    public init(expected: Int) { self.expected = expected }

    public mutating func record(seq: Int64, latencyMs: Int64) {
        if !seqs.insert(seq).inserted { duplicates += 1; return }
        latencies.append(latencyMs)
    }

    public var received: Int { seqs.count }
    /// 진행 중에는 "대기", 끝난 뒤에는 "누락"으로 해석한다.
    public var missing: Int { max(expected - received, 0) }

    /// nearest-rank: 정렬한 값의 ceil(percent/100 × n)번째. 보간하지 않으므로 항상 실제 측정값이다.
    public func percentile(_ percent: Int) -> Int64? {
        guard !latencies.isEmpty, (1...100).contains(percent) else { return nil }
        return latencies.sorted()[(percent * latencies.count + 99) / 100 - 1]
    }
}
