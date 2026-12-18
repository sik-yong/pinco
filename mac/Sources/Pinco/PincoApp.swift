import AppKit
import SwiftUI
import UserNotifications

@main
struct PincoApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var app

    var body: some Scene {
        // HIG the-menu-bar.md › Menu bar extras: 팝오버가 아니라 메뉴를 보여 준다.
        MenuBarExtra {
            PincoMenu(ble: app.ble, notifier: app.notifier)
        } label: {
            StatusIcon(ble: app.ble)
        }
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    let ble = BLEClient()
    let notifier = Notifier()

    func applicationWillFinishLaunching(_ n: Notification) {
        UNUserNotificationCenter.current().delegate = notifier  // 실행 완료 전에 설정해야 클릭을 받는다
        ble.onDummy = { [notifier] seq, body in notifier.post(seq: seq, body: body) }
    }
}

/// 메뉴바 아이콘: SF Symbol 템플릿 이미지라 밝은/어두운 메뉴바에 자동으로 맞는다.
struct StatusIcon: View {
    @ObservedObject var ble: BLEClient
    var body: some View {
        Image(systemName: ble.state == .connected ? "iphone.radiowaves.left.and.right" : "iphone.slash")
            .accessibilityLabel("Pinco: \(ble.state.rawValue)")
    }
}

struct PincoMenu: View {
    @ObservedObject var ble: BLEClient
    @ObservedObject var notifier: Notifier
    @AppStorage("testText") private var text = "ko"

    var body: some View {
        Text(ble.state.rawValue)
        if let b = ble.batch {
            Text(b.finished ? "수신 \(b.received)/\(b.expected) · 누락 \(b.missing) · 중복 \(b.duplicates)"
                            : "수신 중 \(b.received)/\(b.expected) · 대기 \(b.missing)")
            Text("지연 중앙값 \(ms(b.percentile(50))) · 95% \(ms(b.percentile(95)))")
        }
        Divider()
        Menu("PoC 시험") {
            let busy = ble.state != .connected || (ble.batch.map { !$0.finished } ?? false)
            Button("메시지 1개 받기") { ble.requestDummies(n: 1, size: 40, text: text) }.disabled(busy)
            Button("메시지 100개 받기") { ble.requestDummies(n: 100, size: 40, text: text) }.disabled(busy)
            Button("긴 메시지 10개 받기") { ble.requestDummies(n: 10, size: 3500, text: text) }.disabled(busy)
            Divider()
            Picker("글자 종류", selection: $text) {
                Text("영문").tag("ascii"); Text("한글").tag("ko"); Text("이모지").tag("emoji")
            }
        }
        Menu("최근 기록") {
            if ble.log.isEmpty { Text("기록 없음") }
            ForEach(Array(ble.log.enumerated()), id: \.offset) { Text($0.element) }
        }
        Toggle("Mac 알림 보기", isOn: $notifier.enabled)
        Divider()
        Button("Pinco 종료") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }

    private func ms(_ v: Int64?) -> String { v.map { "\($0)ms" } ?? "-" }
}

/// A안: 알림에는 제목만. 본문은 메모리에만 두고 클릭하면 작은 창에 보여 준다.
/// ponytail: PoC라 보관 정책(열람 5분/미열람 1시간/20건)은 미적용, MVP에서 추가.
final class Notifier: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    @Published var enabled = false {
        didSet {
            guard enabled else { return }
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert]) { ok, _ in
                if !ok { DispatchQueue.main.async { self.enabled = false } }
            }
        }
    }
    private var bodies: [String: String] = [:]
    private var order: [String] = []  // 오래된 순
    private var window: NSWindow?

    func post(seq: Int64, body: String) {
        guard enabled else { return }
        let id = UUID().uuidString  // seq는 Galaxy 재시작 시 1로 돌아가므로 알림 ID로 쓰지 않는다
        if bodies.updateValue(body, forKey: id) == nil { order.append(id) }
        if order.count > 20 { bodies.removeValue(forKey: order.removeFirst()) }
        let c = UNMutableNotificationContent()
        // HIG notifications.md: 앱 이름은 넣지 않고(시스템이 아이콘 표시), 확정안대로 본문 칸은 비운다.
        c.title = "테스트 메시지 \(seq)"
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: c, trigger: nil))
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .list])
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        let id = r.notification.request.identifier
        DispatchQueue.main.async { self.show(self.bodies[id] ?? "만료된 본문입니다.") }
        done()
    }

    private func show(_ text: String) {
        let w = window ?? NSWindow(contentRect: NSRect(x: 0, y: 0, width: 360, height: 200),
                                   styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: true)
        w.title = "메시지"
        w.isReleasedWhenClosed = false
        w.contentView = NSHostingView(rootView: ScrollView {
            Text(text).font(.body).textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading).padding(20)
        })
        window = w
        w.center()
        NSApp.activate()
        w.makeKeyAndOrderFront(nil)
    }
}
