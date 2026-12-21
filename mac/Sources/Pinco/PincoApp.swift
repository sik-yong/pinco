import AppKit
import PincoCore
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
        ble.onForget = { [notifier] in notifier.clear() }
        ble.onDummy = { [notifier] seq, body in notifier.post(title: "테스트 메시지 \(seq)", body: body) }
        notifier.clear()  // 비정상 종료로 알림 센터에 남은 지난 실행의 카드를 지운다
        ble.onNotify = { [notifier] in notifier.post(app: $0, title: $1, body: $2) }
    }

    func applicationWillTerminate(_ n: Notification) { notifier.clear() }

    /// 이미 실행 중일 때 Finder나 Spotlight에서 Pinco를 다시 열면 받은 메시지 창을 띄운다.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        notifier.show()
        return false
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
        // 메뉴 막대 앱이라 창이 다른 모니터나 다른 창 뒤에 뜰 수 있다. 포인터가 있는 화면 가운데, 다른 창 위에 띄운다.
        let mouse = NSEvent.mouseLocation
        if let screen = NSScreen.screens.first(where: { NSMouseInRect(mouse, $0.frame, false) }) {
            let f = screen.visibleFrame, s = a.window.frame.size
            a.window.setFrameOrigin(NSPoint(x: f.midX - s.width / 2, y: f.midY - s.height / 2))
        } else {
            a.window.center()
        }
        a.window.level = .floating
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

/// 메뉴바 아이콘: 휴대폰→노트북 화살표. 끊기면 화살표가 빠진다.
/// HIG the-menu-bar.md › Menu bar extras: 검정과 투명만 쓴 템플릿 이미지라 밝은/어두운 메뉴바에 자동으로 맞는다.
struct StatusIcon: View {
    @ObservedObject var ble: BLEClient
    private static let images: [Bool: NSImage] = [true: template("MenuBarIcon"), false: template("MenuBarIconDisconnected")]

    var body: some View {
        Image(nsImage: Self.images[ble.state == .connected]!)
            .accessibilityLabel("Pinco: \(ble.state.rawValue)")
    }

    private static func template(_ name: String) -> NSImage {
        let image = NSImage(named: name) ?? NSImage(systemSymbolName: "iphone", accessibilityDescription: nil)!
        image.isTemplate = true
        return image
    }
}

struct PincoMenu: View {
    @ObservedObject var ble: BLEClient
    @ObservedObject var notifier: Notifier
    @AppStorage("testText") private var text = "ko"

    var body: some View {
        // HIG menus.md › Icons: 같은 묶음 안에서는 모두 아이콘을 두거나 모두 빼고, 자주 쓰는 동작에만 둔다.
        Label(ble.state.rawValue, systemImage: stateSymbol)
        if ble.missed > 0 { Text("받지 못한 알림 \(ble.missed)개 · 휴대폰에서 확인") }
        Divider()
        let count = notifier.items.count, unread = notifier.items.filter { !$0.opened }.count
        Button { notifier.show() } label: {
            Label(count == 0 ? "받은 메시지 보기" : unread > 0 ? "받은 메시지 \(count)개 · 안 읽음 \(unread)" : "받은 메시지 \(count)개",
                  systemImage: "tray.full")
        }
        // 원본은 휴대폰에 남으므로 확인을 묻지 않는다.
        Button { notifier.clear() } label: { Label("지금 모두 지우기", systemImage: "trash") }.disabled(count == 0)
        Divider()
        Toggle("Mac에서 알림 받기", isOn: $notifier.enabled)
        Divider()
        registration
        Divider()
        // 시험용 기능은 평소 메뉴에서 숨겨 둔다.
        Menu("개발") { developer }
        Button("Pinco 종료") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }

    private var stateSymbol: String {
        switch ble.state {
        case .connected: "checkmark.circle.fill"
        case .off, .unauthorized, .refused, .ownedElsewhere: "exclamationmark.triangle.fill"
        case .unregistered: "plus.circle"
        default: "arrow.triangle.2.circlepath"
        }
    }

    @ViewBuilder private var registration: some View {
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
    }

    @ViewBuilder private var developer: some View {
        if let b = ble.batch {
            Text(b.finished ? "수신 \(b.received)/\(b.expected) · 누락 \(b.missing) · 중복 \(b.duplicates)"
                            : "수신 중 \(b.received)/\(b.expected) · 대기 \(b.missing)")
            Text("지연 중앙값 \(ms(b.percentile(50))) · 95% \(ms(b.percentile(95)))")
            Divider()
        }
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
