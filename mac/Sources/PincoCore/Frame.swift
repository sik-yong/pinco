import Foundation

/// docs/PROTOCOL.md 프레임: [ver u8][flags u8][msgId u16][index u16][count u16] + payload (big-endian)
public enum Frame {
    public static let headerSize = 8
    public static let version: UInt8 = 1
    public static let maxMessage = 4096
    public static let maxValue = 512

    /// 메시지를 조각으로 나눈다. 한도를 넘거나 조각 공간이 없으면 nil.
    public static func split(_ message: Data, msgId: UInt16, maxValueLength: Int) -> [Data]? {
        let chunk = min(maxValueLength, maxValue) - headerSize
        guard chunk > 0, !message.isEmpty, message.count <= maxMessage else { return nil }
        let bytes = [UInt8](message)
        let count = (bytes.count + chunk - 1) / chunk
        return (0..<count).map { i in
            var d: [UInt8] = [version, 0]
            d += be(msgId) + be(UInt16(i)) + be(UInt16(count))
            d += bytes[(i * chunk)..<min((i + 1) * chunk, bytes.count)]
            return Data(d)
        }
    }

    static func be(_ v: UInt16) -> [UInt8] { [UInt8(v >> 8), UInt8(v & 0xFF)] }
}

/// 한 번에 미완성 메시지 하나만 들고 있는 재조립기.
public struct Reassembler {
    private var msgId: UInt16 = 0
    private var count = 0
    private var next = 0
    private var buffer: [UInt8] = []
    private var lastAt: TimeInterval?  // 마지막 정상 조각 시각
    public let timeout: TimeInterval

    public init(timeout: TimeInterval = 5) { self.timeout = timeout }

    public mutating func reset() { lastAt = nil; buffer = [] }

    /// 조각 하나를 받는다. 메시지가 완성되면 원문 바이트를 돌려준다.
    /// now: 단조 증가 시각(초). 벽시계 변경에 영향받지 않도록 systemUptime을 쓴다.
    public mutating func accept(_ value: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Data? {
        guard value.count <= Frame.maxValue else { reset(); return nil }
        let b = [UInt8](value)
        guard b.count > Frame.headerSize, b[0] == Frame.version, b[1] == 0 else { reset(); return nil }
        let id = UInt16(b[2]) << 8 | UInt16(b[3])
        let index = Int(b[4]) << 8 | Int(b[5])
        let total = Int(b[6]) << 8 | Int(b[7])
        guard (1...Frame.maxMessage).contains(total), index < total else { reset(); return nil }

        if index == 0 {
            msgId = id; count = total; next = 0; buffer = []
        } else {
            guard let last = lastAt, now - last < timeout,
                  id == msgId, total == count, index == next else { reset(); return nil }
        }
        buffer += b[Frame.headerSize...]
        guard buffer.count <= Frame.maxMessage else { reset(); return nil }
        next += 1
        lastAt = now
        guard next == count else { return nil }
        let done = Data(buffer)
        reset()
        return done
    }
}

/// strict UTF-8: 잘못된 바이트가 있으면 nil (대체 문자로 바꾸지 않는다).
public func strictUTF8(_ data: Data) -> String? { String(data: data, encoding: .utf8) }
