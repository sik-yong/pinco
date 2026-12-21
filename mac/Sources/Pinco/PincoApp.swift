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
        ble.onCode = { [weak self] in self?.showCode($0) }
        ble.onRegisterFailed = { [weak self] in self?.showFailure(owned: $0) }
        ble.onUnregister = { [notifier] in notifier.clear() }
        ble.onDummy = { [notifier] seq, body in notifier.post(title: "테스트 메시지 \(seq)", body: body) }
        ble.onNotify = { [notifier] in notifier.post(app: $0, title: $1, body: $2) }
    }

    // MARK: 등록 창
    // HIG alerts.md › Content, Buttons: 제목에 상황을 적고, 동작 이름을 버튼에 쓰고, Esc로 취소한다.
    // 떠 있는 동안에도 BLE 콜백을 받고 끊기면 닫아야 하므로 modal로 띄우지 않는다.

    private var alert: NSAlert?
    private var accept: (() -> Void)?
    private var reject: (() -> Void)?

    private func showCode(_ code: String?) {
        guard let code else { return closeAlert() }
        // 읽지 않고 Return으로 넘기지 않도록 기본 버튼을 두지 않는다.
        show("Galaxy에도 같은 숫자가 보이나요?", "숫자가 모두 같을 때만 등록하세요.",
             button: "등록", isDefault: false, digits: code,
             accept: { [ble] in ble.confirmRegistration() }, reject: { [ble] in ble.cancelRegistration() })
    }

    private func showFailure(owned: Bool) {
        show(owned ? "Galaxy에 이미 등록된 Mac이 있습니다" : "Galaxy를 등록하지 못했습니다",
             owned ? "휴대폰의 Pinco에서 등록을 해제하고 Mac 등록을 누른 다음 다시 시도하세요."
                   : "휴대폰의 Pinco에서 Mac 등록을 누른 다음 다시 시도하세요.",
             button: "다시 시도", isDefault: true, accept: { [ble] in ble.register() }, reject: {})
    }

    private func show(_ title: String, _ detail: String, button: String, isDefault: Bool, digits: String? = nil,
                      accept: @escaping () -> Void, reject: @escaping () -> Void) {
        closeAlert()
        let a = NSAlert()
        a.messageText = title
        a.informativeText = detail
        if let digits {
            let d = Array(digits), groups = stride(from: 0, to: d.count, by: 5).map { String(d[$0..<min($0 + 5, d.count)]) }
            let label = NSTextField(labelWithString: groups.prefix(3).joined(separator: "  ") + "\n" + groups.dropFirst(3).joined(separator: "  "))
            label.font = .monospacedDigitSystemFont(ofSize: 17, weight: .semibold)
            label.setAccessibilityLabel(groups.map { $0.map(String.init).joined(separator: " ") }.joined(separator: ", "))
            label.sizeToFit()
            a.accessoryView = label
        }
        let first = a.addButton(withTitle: button), cancel = a.addButton(withTitle: "취소")
        if !isDefault { first.keyEquivalent = "" }
        cancel.keyEquivalent = "\u{1b}"
        first.target = self; first.action = #selector(acceptAlert)
        cancel.target = self; cancel.action = #selector(rejectAlert)
        a.layout()
        alert = a
        self.accept = accept
        self.reject = reject
        a.window.center()
        NSApp.activate()
        a.window.makeKeyAndOrderFront(nil)
    }

    private func closeAlert() {
        alert?.window.orderOut(nil)
        alert = nil
        accept = nil
        reject = nil
    }

    @objc private func acceptAlert() { let run = accept; closeAlert(); run?() }
    @objc private func rejectAlert() { let run = reject; closeAlert(); run?() }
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
        if ble.missed > 0 { Text("받지 못한 알림 \(ble.missed)개 · 휴대폰에서 확인") }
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
        Toggle("Mac에서 알림 받기", isOn: $notifier.enabled)
        Divider()
        if ble.refused {
            Button("다시 연결") { ble.retry() }
            Button("Galaxy 다시 등록…") { confirmUnregister(thenRegister: true) }
        } else if ble.registered != nil {
            Button("Galaxy 등록 해제…") { confirmUnregister(thenRegister: false) }
        } else if ble.registering {
            Button("Galaxy 등록 취소") { ble.cancelRegistration() }
        } else {
            Button("Galaxy 등록…") { ble.register() }.disabled(ble.state == .off || ble.state == .unauthorized)
        }
        Divider()
        Button("Pinco 종료") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }

    private func confirmUnregister(thenRegister: Bool) {
        let alert = NSAlert()
        alert.messageText = thenRegister ? "기존 등록을 해제하고 다시 등록할까요?" : "이 Galaxy의 등록을 해제할까요?"
        alert.informativeText = "다시 연결하려면 Mac과 휴대폰에서 모두 등록해야 합니다."
        alert.addButton(withTitle: thenRegister ? "다시 등록" : "등록 해제")
        alert.addButton(withTitle: "취소").keyEquivalent = "\u{1b}"
        NSApp.activate()
        if alert.runModal() == .alertFirstButtonReturn { thenRegister ? ble.reregister() : ble.unregister() }
    }

    private func ms(_ v: Int64?) -> String { v.map { "\($0)ms" } ?? "-" }
}

/// A안: 알림에는 제목만. 본문은 메모리에만 두고 클릭하면 작은 창에 보여 준다.
/// ponytail: PoC라 보관 정책(열람 5분/미열람 1시간/20건)은 미적용, MVP에서 추가.
final class Notifier: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    @Published var enabled = UserDefaults.standard.bool(forKey: "notify") {
        didSet {
            UserDefaults.standard.set(enabled, forKey: "notify")
            guard enabled else { return }
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert]) { ok, _ in
                if !ok { DispatchQueue.main.async { self.enabled = false } }
            }
        }
    }
    private var bodies: [String: String] = [:]
    private var order: [String] = []  // 오래된 순
    private var window: NSWindow?

    func post(app: String = "", title: String, body: String) {
        guard enabled else { return }
        let id = UUID().uuidString
        if bodies.updateValue(body, forKey: id) == nil { order.append(id) }
        if order.count > 20 { bodies.removeValue(forKey: order.removeFirst()) }
        let c = UNMutableNotificationContent()
        // HIG notifications.md: Pinco 이름은 넣지 않는다(시스템이 아이콘 표시). 확정안대로 본문 칸은 비운다.
        c.title = title.isEmpty ? app : title
        c.subtitle = title.isEmpty ? "" : app
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: c, trigger: nil))
    }

    /// 등록을 해제하면 받은 본문과 알림을 모두 지운다.
    func clear() {
        bodies = [:]
        order = []
        window?.close()
        window?.contentView = nil
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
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
