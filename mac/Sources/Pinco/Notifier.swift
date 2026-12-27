import AppKit
import PincoCore
import SwiftUI
import UserNotifications

/// 알림 카드에 "[앱]제목"과 내용을 보여 주고, 클릭하면 아직 지우지 않은 메시지 목록에서 그 메시지를 연다.
/// 카드 내용은 macOS 알림 센터에도 저장되므로 Inbox에서 지울 때 카드도 함께 지운다.
final class Notifier: NSObject, ObservableObject, UNUserNotificationCenterDelegate, NSWindowDelegate {
    @Published var enabled = UserDefaults.standard.bool(forKey: "notify") {
        didSet {
            UserDefaults.standard.set(enabled, forKey: "notify")
            guard enabled else { return }
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert]) { ok, _ in
                if !ok { DispatchQueue.main.async { self.enabled = false } }
            }
        }
    }
    @Published private(set) var items: [Inbox.Item] = []  // 최신순
    /// 연 메시지. 클릭, Return, 알림 클릭으로만 바뀐다.
    @Published private(set) var selection: String?
    /// 목록에서 강조한 줄. 화살표 키나 SwiftUI가 스스로 바꿀 수 있으므로 강조만 하고 열지 않는다.
    @Published var highlight: String?
    @Published private(set) var gone = false  // 고른 메시지가 이미 지워졌다
    private var inbox = Inbox()
    private var timer: Timer?      // 가장 이른 만료 하나만. 보관 중인 본문이 없으면 없다
    private var window: NSWindow?
    private var cards: Set<String> = []  // 알림 센터에 올린 것 중 아직 지우지 않은 것
    private var systemAsleep = false
    private var screenAsleep = false
    private var away = false       // 다른 사용자 세션이 앞에 있는 중
    private var hiddenAt = ContinuousClock.now  // 잠자기·세션 전환이나 복귀 시각. 이보다 먼저 받은 클릭은 버린다

    override init() {
        super.init()
        let center = NSWorkspace.shared.notificationCenter
        center.addObserver(self, selector: #selector(systemSleep), name: NSWorkspace.willSleepNotification, object: nil)
        center.addObserver(self, selector: #selector(systemWake), name: NSWorkspace.didWakeNotification, object: nil)
        center.addObserver(self, selector: #selector(screenSleep), name: NSWorkspace.screensDidSleepNotification, object: nil)
        center.addObserver(self, selector: #selector(screenWake), name: NSWorkspace.screensDidWakeNotification, object: nil)
        center.addObserver(self, selector: #selector(leave), name: NSWorkspace.sessionDidResignActiveNotification, object: nil)
        center.addObserver(self, selector: #selector(comeBack), name: NSWorkspace.sessionDidBecomeActiveNotification, object: nil)
        // 화면만 잠그면 위 이벤트가 오지 않는다(macOS 27.2 실측). 이 신호는 문서에 없으므로 창을 닫는 데만 쓴다.
        // 신호가 사라져도 본문은 5분 기한에 닫힌다. 앱이 비활성이어도 바로 받아야 한다.
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(conceal), name: .init("com.apple.screenIsLocked"), object: nil,
            suspensionBehavior: .deliverImmediately)
        // 로그아웃·전원 끄기. Pinco 종료는 AppDelegate가 처리한다.
        center.addObserver(self, selector: #selector(clear), name: NSWorkspace.willPowerOffNotification, object: nil)
    }

    func post(app: String = "", title: String, body: String) {
        guard enabled else { return }
        let id = UUID().uuidString
        inbox.add(id: id, app: app, title: title, body: body, now: .now)
        cards.insert(id)
        refresh()
        let c = UNMutableNotificationContent()
        // HIG notifications.md: Pinco 이름은 넣지 않는다(시스템이 아이콘 표시). 긴 내용은 시스템이 줄인다.
        c.title = (app.isEmpty ? "" : "[\(app)]") + title
        c.body = body
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: c, trigger: nil)) { _ in
            // 올리는 사이에 지운 것이면 뒤늦게 나타난 카드도 지운다.
            DispatchQueue.main.async { if !self.cards.contains(id) { self.removeCards([id]) } }
        }
    }

    /// 받은 본문과 알림을 모두 지운다.
    @objc func clear() {
        inbox.removeAll()
        refresh()
        hide()
        UNUserNotificationCenter.current().removeAllPendingNotificationRequests()
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
    }

    /// 아직 표시되지 않은 요청과 이미 표시된 카드를 함께 지운다.
    private func removeCards(_ ids: [String]) {
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: ids)
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ids)
    }

    /// 만료된 본문을 지우고, 남은 것이 없으면 창을 닫고, 다음 만료를 예약한다.
    private func refresh() {
        let now = ContinuousClock.now
        inbox.purge(now)
        let old = cards.subtracting(inbox.items.map(\.id))
        if !old.isEmpty {
            cards.subtract(old)
            removeCards(Array(old))
        }
        let hadItems = !items.isEmpty
        items = inbox.items.reversed()
        if let selection, !items.contains(where: { $0.id == selection }) {
            self.selection = nil
            gone = true
        }
        if let highlight, !items.contains(where: { $0.id == highlight }) { self.highlight = nil }
        if hadItems, items.isEmpty { hide() }
        timer?.invalidate()
        timer = inbox.nextExpiry.map { next in
            let t = Timer(timeInterval: seconds(now.duration(to: next)), repeats: false) { [weak self] _ in self?.refresh() }
            RunLoop.main.add(t, forMode: .common)  // 메뉴가 열려 있어도 제때 지운다
            return t
        }
    }

    private func seconds(_ d: Duration) -> TimeInterval { d / .seconds(1) }

    func deletes(_ item: Inbox.Item) -> Date { Date(timeIntervalSinceNow: seconds(ContinuousClock.now.duration(to: item.expires))) }

    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        let id = n.request.identifier
        DispatchQueue.main.async { done(self.cards.contains(id) ? [.banner, .list] : []) }
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        let id = r.notification.request.identifier
        let clicked = ContinuousClock.now
        DispatchQueue.main.async {
            // 누른 뒤 잠자기나 세션 전환으로 창을 닫았다면 늦게 다시 열지 않는다.
            guard !self.systemAsleep, !self.screenAsleep, !self.away, clicked > self.hiddenAt else { return }
            self.show(id)
        }
        done()
    }

    // MARK: 메시지 창

    /// 누른 메시지를 연다. 이 순간이 처음 연 시각이 된다.
    func read(_ id: String) {
        selection = id
        highlight = id
        gone = inbox.open(id, now: .now) == nil
        // 목록에서 읽은 것도 알림 센터에 읽지 않은 것처럼 남기지 않는다.
        cards.remove(id)
        removeCards([id])
        refresh()
    }

    /// 메뉴·앱 다시 열기에서는 id 없이 목록만 연다. 비어 있어도 연다.
    func show(_ id: String? = nil) {
        refresh()
        if let id {
            if items.contains(where: { $0.id == id }) { read(id) } else { selection = nil; gone = true }
        }
        let w = window ?? makeWindow()
        // macOS 14부터 activate()는 앞의 앱이 양보해야 통한다. 거절되면 창이 다른 앱 뒤에 깔려
        // 안 뜬 것처럼 보이므로(macOS 27.2 재현) 활성화와 별개로 창은 맨 앞에 올린다.
        w.makeKeyAndOrderFront(nil)
        w.orderFrontRegardless()
        NSApp.activate()
    }

    private func makeWindow() -> NSWindow {
        // HIG windows.md: 시스템 창을 그대로 쓴다. 잠깐 보는 창이라 최소화는 두지 않는다.
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 580, height: 340),
                         styleMask: [.titled, .closable, .resizable, .fullSizeContentView], backing: .buffered, defer: true)
        w.title = "받은 메시지"
        w.contentMinSize = NSSize(width: 480, height: 260)
        w.isReleasedWhenClosed = false
        w.isRestorable = false  // 창 내용이 저장된 앱 상태로 디스크에 남지 않게 한다
        w.delegate = self
        let view = NSHostingView(rootView: MessagesView(notifier: self))
        view.sizingOptions = []  // 내용에 따라 창 크기를 바꾸지 않고 사용자가 정한 크기를 지킨다
        view.sceneBridgingOptions = .all
        w.contentView = view
        w.center()
        w.setFrameAutosaveName("messages")  // 위치와 크기만 기억한다
        window = w
        return w
    }

    private func hide() { window?.close() }

    @objc private func systemSleep() { systemAsleep = true; conceal() }
    @objc private func screenSleep() { screenAsleep = true; conceal() }
    @objc private func leave() { away = true; conceal() }
    @objc private func screenWake() { screenAsleep = false; hiddenAt = .now }
    @objc private func comeBack() { away = false; hiddenAt = .now }
    @objc private func systemWake() {
        systemAsleep = false
        hiddenAt = .now
        refresh()  // 잠자는 동안 Timer는 멈추므로 지난 것을 바로 지운다
    }

    @objc private func conceal() {
        hiddenAt = .now
        hide()
    }

    /// 사용자가 닫든 앱이 닫든 화면에 있던 본문도 놓아준다.
    func windowWillClose(_ n: Notification) {
        window?.contentView = nil
        window = nil
        selection = nil
        highlight = nil
        gone = false
    }
}

/// 왼쪽은 목록, 오른쪽은 고른 메시지. 목록만 보면 삭제 기한이 바뀌지 않으므로 목록에는 내용을 넣지 않는다.
struct MessagesView: View {
    @ObservedObject var notifier: Notifier

    var body: some View {
        if #available(macOS 15, *) {
            // 바탕화면이 살짝 비치는 시스템 재질. 글자 대비는 시스템이 맞춘다.
            split.containerBackground(.regularMaterial, for: .window)
        } else {
            split
        }
    }

    private var split: some View {
        NavigationSplitView {
            // 화살표 키는 강조만 옮기고, 클릭·Return·더블클릭에서 연다.
            List(notifier.items, selection: $notifier.highlight) { item in
                row(item).onTapGesture { notifier.read(item.id) }  // 누른 그 줄만 연다
            }
            .contextMenu(forSelectionType: String.self, menu: { _ in }) { ids in
                if let id = ids.first { notifier.read(id) }
            }
            .navigationSplitViewColumnWidth(min: 200, ideal: 230, max: 300)
        } detail: {
            detail.navigationTitle("받은 메시지")
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .toolbar {
                    // 시스템 도구 막대 버튼은 macOS가 Liquid Glass로 그린다. 내용 영역에는 유리를 쓰지 않는다.
                    ToolbarItem(placement: .primaryAction) {
                        Button { notifier.clear() } label: { Label("모두 지우기", systemImage: "trash") }
                            .help("받은 메시지를 지금 모두 지웁니다")
                            .disabled(notifier.items.isEmpty)
                    }
                }
        }
    }

    private func row(_ item: Inbox.Item) -> some View {
        VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: 6) {
                    Text(name(item)).font(.headline).lineLimit(1)
                    Spacer(minLength: 4)
                    Text(item.received.formatted(date: .omitted, time: .shortened))
                        .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                }
                HStack(spacing: 6) {
                    Text(item.title.isEmpty ? " " : item.app).font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
                    Spacer(minLength: 4)
                    // Mail처럼 열지 않은 메시지를 점으로 표시한다. 색만으로 전달하지 않도록 읽기 레이블도 단다.
                    if !item.opened { Circle().fill(.tint).frame(width: 8, height: 8) }
                }
        }
        .padding(.vertical, 4)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())  // 글자가 없는 곳을 눌러도 연다
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(item.opened ? "" : "안 읽음, ")\(name(item)), \(item.title.isEmpty ? "" : item.app + ", ")\(item.received.formatted(date: .omitted, time: .shortened))")
        .accessibilityAction { notifier.read(item.id) }
    }

    @ViewBuilder private var detail: some View {
        if notifier.highlight == notifier.selection, let item = notifier.items.first(where: { $0.id == notifier.selection }) {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(name(item)).font(.title3.bold()).textSelection(.enabled)
                            Text(item.title.isEmpty ? item.received.formatted(date: .omitted, time: .shortened)
                                                    : "\(item.app) · \(item.received.formatted(date: .omitted, time: .shortened))")
                                .font(.subheadline).foregroundStyle(.secondary)
                        }
                    // 남은 시간을 매초 다시 그리지 않도록 시각으로 적는다.
                    Label("\(notifier.deletes(item).formatted(date: .omitted, time: .shortened))에 자동으로 지워짐", systemImage: "timer")
                        .font(.caption).foregroundStyle(.secondary)
                        .padding(.horizontal, 8).padding(.vertical, 3)
                        .background(.quaternary, in: Capsule())
                    Divider()
                    Text(item.body).font(.body).lineSpacing(3).textSelection(.enabled)
                        .frame(maxWidth: 560, alignment: .leading)  // 긴 줄은 읽기 어려우므로 폭을 제한한다
                }
                .frame(maxWidth: .infinity, alignment: .leading).padding(24)
            }
            .id(item.id)  // 다른 메시지를 고르면 맨 위부터 보여 준다
        } else if notifier.highlight != nil, notifier.highlight != notifier.selection {
            ContentUnavailableView("Return 키를 누르면 열립니다", systemImage: "envelope",
                                   description: Text("연 메시지는 5분 뒤 지워집니다."))
        } else if notifier.gone {
            ContentUnavailableView("지워진 메시지", systemImage: "clock.badge.xmark",
                                   description: Text("휴대폰에서 확인하세요."))
        } else {
            if notifier.items.isEmpty {
                ContentUnavailableView("받은 메시지가 없습니다", systemImage: "tray",
                                       description: Text("선택한 앱의 새 알림이 오면 여기에 1시간 동안 보관됩니다."))
            } else {
                ContentUnavailableView("메시지를 선택하세요", systemImage: "envelope",
                                       description: Text("연 메시지는 5분 뒤 지워집니다."))
            }
        }
    }

    private func name(_ item: Inbox.Item) -> String { item.title.isEmpty ? item.app : item.title }
}
