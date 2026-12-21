import Foundation

/// 받은 본문의 임시 보관함. 프로세스 메모리에만 있다.
/// 처음 연 뒤 5분, 열지 않으면 받은 뒤 1시간에 지우고, 최대 20건을 둔다.
/// 시계를 바꾸거나 Mac이 잠자도 기한이 밀리지 않도록 잠자는 시간도 세는 ContinuousClock을 쓴다.
public struct Inbox {
    public typealias Instant = ContinuousClock.Instant

    public struct Item: Identifiable {
        public let id: String, app: String, title: String, body: String
        public let received = Date()  // 표시용. 만료 계산에는 쓰지 않는다
        public fileprivate(set) var expires: Instant
        public fileprivate(set) var opened = false
    }

    public static let limit = 20
    public private(set) var items: [Item] = []  // 받은 순서

    public init() {}

    public mutating func add(id: String, app: String, title: String, body: String, now: Instant) {
        purge(now)
        if items.count >= Self.limit {
            // 열지 않은 것 중 가장 오래된 것부터. 모두 열었다면 가장 먼저 만료될 것을 지운다.
            let victim = items.firstIndex { !$0.opened }
                ?? items.indices.min { items[$0].expires < items[$1].expires }!
            items.remove(at: victim)
        }
        items.append(Item(id: id, app: app, title: title, body: body, expires: now + .seconds(3600)))
    }

    /// 처음 열 때만 기한을 5분으로 정한다. 다시 열어도 늘어나지 않는다. 지워졌으면 nil.
    public mutating func open(_ id: String, now: Instant) -> Item? {
        purge(now)
        guard let i = items.firstIndex(where: { $0.id == id }) else { return nil }
        if !items[i].opened {
            items[i].opened = true
            items[i].expires = now + .seconds(300)
        }
        return items[i]
    }

    public mutating func purge(_ now: Instant) { items.removeAll { $0.expires <= now } }
    public mutating func removeAll() { items = [] }
    public var nextExpiry: Instant? { items.map(\.expires).min() }
}
