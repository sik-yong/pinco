import AppKit
import CoreBluetooth
import os
import PincoCore

/// A안 Central.
/// 자원 원칙: 연결된 뒤에는 타이머·폴링이 없다. 끊기면 OS 대기 연결(컨트롤러가 처리, 저전력)을 먼저 쓴다.
/// 상태 원칙: 모든 콜백은 "현재 대상(target)인지"를 가장 먼저 확인한다. 취소는 비동기이므로
/// 취소한 기기는 closing에 두고, 그 결과 콜백을 받은 뒤에만 다시 스캔한다.
final class BLEClient: NSObject, ObservableObject {
    private static let logger = Logger(subsystem: "dev.pinco.mac", category: "ble")
    enum State: String {
        case off = "Bluetooth 꺼짐", unauthorized = "Bluetooth 권한 필요"
        case scanning = "Galaxy 찾는 중", connecting = "연결 중", handshaking = "보안 연결 확인 중"
        case waiting = "잠시 후 다시 연결", connected = "연결됨"
        case unregistered = "Galaxy 등록 필요", confirming = "등록 확인 중"
        case ownedElsewhere = "Galaxy에 이미 등록된 Mac이 있음"
        case refused = "Galaxy의 등록 정보가 다름"
    }

    static let service = CBUUID(string: "2065DDB6-FA24-45AF-BB0C-B9E1332A36A9")
    static let txUUID = CBUUID(string: "11544672-5378-458A-90DC-28820E78CAA1")
    static let rxUUID = CBUUID(string: "9A21F2BB-EA39-45A9-BBAE-5DE3BF9E73BA")

    @Published private(set) var state: State = .off
    @Published private(set) var log: [String] = []
    @Published private(set) var batch: Batch?

    var onDummy: ((Int64, String) -> Void)?
    var onNotify: ((_ app: String, _ title: String, _ body: String) -> Void)?
    @Published private(set) var missed = 0  // 지난 연결 뒤로 Galaxy가 보내지 못한 알림 수
    var onCode: ((String?) -> Void)?   // 등록 확인 창을 연다. nil이면 닫는다
    var onForget: (() -> Void)?        // 등록 해제. 받은 본문을 모두 지운다
    var onRegisterFailed: ((_ owned: Bool) -> Void)?   // owned: Galaxy에 이미 등록된 Mac이 있다

    /// 등록한 Galaxy. id는 CoreBluetooth가 이 Mac에서 붙인 식별자로 연결할 기기를 고르는 데만 쓰고,
    /// 상대가 진짜인지는 등록 때 사용자가 확인한 공개키로 검증한다.
    struct Galaxy { let id: UUID, key: Data }
    @Published private(set) var registered: Galaxy? = {
        guard let id = UserDefaults.standard.string(forKey: "galaxy").flatMap(UUID.init),
              let key = UserDefaults.standard.data(forKey: "galaxyKey"), GalaxyKey.isValid(key) else { return nil }
        return Galaxy(id: id, key: key)
    }()
    @Published private(set) var refused = false    // Galaxy가 거절해 사용자의 선택을 기다리는 중. 등록은 지우지 않는다
    private var verifier: Verifier?                // 이 연결에서 AUTH를 보낸 뒤부터 있다. 있으면 서명 메시지만 받는다
    private var offeredKey: Data?                  // 등록 확인 중인 Galaxy의 공개키
    @Published private(set) var registering = false
    private var registerTimer: Timer?
    private var registerUntil = Date.distantPast
    private var idleState: State = .unregistered   // 등록이 없을 때 보여 줄 상태

    private var central: CBCentralManager!
    private var target: CBPeripheral?
    private var closing: CBPeripheral?
    private var scanDelay: TimeInterval = 0   // 정리가 끝난 뒤 스캔까지 기다릴 시간
    private var reusedLink = false            // 유지된 연결을 쓴 뒤 HELLO 성공이나 스캔 발견 전까지 true
    private var directTried = false           // 저장 식별자로 직접(대기) 연결을 이미 시도함. HELLO 성공이나 스캔 발견 전까지 true
    private var discovering: CBService?       // 특성 탐색을 요청한 서비스. 이 객체의 응답만 한 번 받는다
    private var rediscovered = false          // 같은 링크에서 서비스를 다시 읽었는지 (링크당 한 번)
    private var relinked = false              // 새 연결 요청을 즉시 따른 뒤 정상 HELLO를 받기 전까지 true
    private var tx: CBCharacteristic?
    private var rx: CBCharacteristic?
    private var reassembler = Reassembler()
    private var msgId: UInt16 = 0
    private var timer: Timer?          // 한 번에 하나: 연결 대기 fallback / 핸드셰이크 기한 / 정리 대기 / 재시도 대기
    private var batchTimer: Timer?     // 활성 배치의 무응답 기한
    private var pendingFrames: [Data] = []
    private var retryDelay: TimeInterval = 2

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
    }

    // MARK: 등록

    /// 2분 동안만 새 Galaxy를 찾는다. 숫자를 비교해 양쪽에서 승인해야 저장한다.
    func register() {
        guard registered == nil, !registering else { return }
        registering = true
        registerUntil = Date(timeIntervalSinceNow: 120)
        registerTimer = Timer.scheduledTimer(withTimeInterval: 120, repeats: false) { [weak self] _ in
            self?.failRegistration(.unregistered, "등록 시간이 지남")
        }
        restart("등록 시작")
    }

    func cancelRegistration(_ reason: String = "등록 취소") { endRegistration(.unregistered, reason) }

    func confirmRegistration() {
        guard state == .confirming, verifier == nil, let key = offeredKey, Date() < registerUntil else {
            return note("등록 승인 무시: 상태=\(state.rawValue) 확인중=\(verifier != nil) 키=\(offeredKey != nil) 시간초과=\(Date() >= registerUntil)")
        }
        note("Galaxy에서도 등록을 누르세요.")
        authenticate(key)
    }

    /// 이 연결에서만 쓰는 nonce를 보낸다. 이제부터는 이 키로 서명한 메시지만 받는다.
    private func authenticate(_ key: Data) {
        guard let v = Verifier(spki: key) else { return reconnectLater("Galaxy 확인 키가 잘못됨") }
        verifier = v
        send(["v": 1, "t": "AUTH", "ts": epochMs(), "nonce": v.nonce.base64EncodedString()])
    }

    /// 확인되지 않은 신호이므로 등록과 받은 본문을 지우지 않고 연결만 멈춘다.
    private func refuse(_ reason: String) {
        if onCandidate { return dropCandidate(reason) }
        refused = true
        restart(reason)
    }

    func retry() {
        refused = false
        rejectedCandidates.removeAll()
        restart("다시 연결")
    }

    func reregister() {
        unregister("다시 등록")
        register()
    }

    func unregister(_ reason: String = "등록 해제") {
        registered = nil
        refused = false
        UserDefaults.standard.removeObject(forKey: "galaxy")
        UserDefaults.standard.removeObject(forKey: "galaxyKey")
        onForget?()
        endRegistration(.unregistered, reason)
    }

    private func endRegistration(_ idle: State, _ reason: String) {
        registerTimer?.invalidate()
        registering = false
        idleState = idle
        restart(reason)
    }

    private func failRegistration(_ idle: State, _ reason: String) {
        endRegistration(idle, reason)
        onRegisterFailed?(idle == .ownedElsewhere)
    }

    /// 지금 하던 연결이나 대기를 끝내고 등록 상태에 맞게 처음부터 다시 한다.
    private func restart(_ reason: String) {
        if target != nil { return close(reason, scanAfter: 0) }
        note(reason)
        if closing != nil { scanDelay = 0; return }
        guard central.state == .poweredOn else { return }
        central.stopScan()
        timer?.invalidate()
        reusedLink = false
        directTried = false
        scan()
    }

    /// macOS가 같은 Galaxy에 새 식별자를 붙이는 경우가 있다(앱 재설치 뒤 확인). 저장한 식별자를 먼저 찾고,
    /// 10초 안에 안 보이면 다른 식별자의 Pinco 기기도 후보로 시도한다. 진짜인지는 등록한 공개키 서명으로만 판단하고,
    /// 확인되면 새 식별자를 저장한다. 실패한 후보는 이 후보만 빼고 바로 다음 후보를 찾는다.
    /// 실패한 후보는 60초 동안만 빠지고, 스캔 중이면 그 시각에 스캔을 다시 시작해 재평가한다.
    private var widened = false
    private var stayWidened = false  // 후보 하나가 실패하면 다음 스캔에서 10초를 다시 기다리지 않는다
    private var rejectedCandidates: [UUID: Date] = [:]  // 후보 식별자 → 다시 시도할 수 있는 시각
    private func allowed(_ p: CBPeripheral) -> Bool {
        guard let galaxy = registered else { return registering }
        return p.identifier == galaxy.id || (widened && (rejectedCandidates[p.identifier].map { $0 <= Date() } ?? true))
    }
    private var onCandidate: Bool {
        guard let galaxy = registered, let p = target else { return false }
        return p.identifier != galaxy.id
    }
    private func dropCandidate(_ reason: String) {
        if let p = target { rejectedCandidates[p.identifier] = Date(timeIntervalSinceNow: 60) }
        stayWidened = true
        close("\(reason) → 다른 후보 찾기", scanAfter: 0)
    }
    private func widen() {
        guard state == .scanning, !widened else { return }
        widened = true
        note("저장한 식별자로 찾지 못해 다른 후보도 찾음")
        restartScan()
    }

    /// 이미 보고된 기기도 다시 보고받도록 스캔을 새로 시작하고, 제외가 끝나는 가장 이른 시각에 한 번 다시 한다.
    private func restartScan() {
        guard state == .scanning else { return }
        rejectedCandidates = rejectedCandidates.filter { $0.value > Date() }
        central.stopScan()
        central.scanForPeripherals(withServices: [Self.service])
        armRejectExpiry()
    }

    private func armRejectExpiry() {
        guard let next = rejectedCandidates.values.min() else { return }
        arm(max(1, next.timeIntervalSinceNow)) { $0.restartScan() }
    }

    // MARK: 연결 흐름

    private func scan() {
        guard central.state == .poweredOn else { return }
        guard registered != nil || registering else { state = idleState; return }
        guard !refused else { state = .refused; return }
        // 앱이 꺼진 뒤에도 macOS가 링크를 20초 넘게 유지할 수 있다. 그동안 Galaxy는 발견 신호를 보내지
        // 않을 수 있으므로, 이미 연결된 기기가 있으면 스캔 없이 바로 쓴다.
        // 다른 앱이 잡은 링크도 목록에 남으므로, 재사용이 실패한 다음에는 반드시 실제 스캔을 한다.
        widened = stayWidened
        stayWidened = false
        let linked = central.retrieveConnectedPeripherals(withServices: [Self.service])
        if !reusedLink, let p = linked.first(where: { $0.identifier == registered?.id }) ?? linked.first(where: allowed) {
            reusedLink = true
            note("유지된 연결 사용")
            return adopt(p)
        }
        // 잠자기 뒤 macOS가 링크를 유지해도 위 목록이 비는 경우가 있다(실기기 확인). 그때 Galaxy는 구독 중이라
        // 여겨 발견 신호를 멈추므로 스캔으로는 찾지 못한다. 저장한 식별자로 직접 연결하면 남은 링크나 신호에 붙는다.
        // 이미 직접 연결을 시도했으면(끊긴 뒤 대기 연결 포함) 건너뛰고 실제 스캔을 한다.
        if !reusedLink, !directTried, let id = registered?.id, let p = central.retrievePeripherals(withIdentifiers: [id]).first {
            directTried = true
            note("유지 연결 \(linked.count)개 → 등록한 Galaxy에 직접 연결 시도")
            return adopt(p)
        }
        // 유지된 연결을 쓰지 않은 이유를 남긴다(식별자 원문 없이).
        note("유지 연결 \(linked.count)개, 등록 식별자 \(linked.contains { $0.identifier == registered?.id } ? "있음" : "없음"), 재사용 건너뜀=\(reusedLink) → 스캔")
        state = .scanning
        central.scanForPeripherals(withServices: [Self.service])
        if registered != nil { widened ? armRejectExpiry() : arm(10) { $0.widen() } }
    }

    private func adopt(_ p: CBPeripheral) {
        target = p
        p.delegate = self
        connect(p)
    }

    private func connect(_ p: CBPeripheral) {
        state = .connecting
        central.connect(p)
        // 30초 안에 안 붙으면 Galaxy 주소가 바뀌었을 수 있으니 대상을 버리고 스캔한다.
        arm(30) { $0.onCandidate ? $0.dropCandidate("30초 내 연결 안 됨") : $0.close("30초 내 연결 안 됨 → 다시 찾기", scanAfter: 0) }
    }

    /// 오류 뒤 재연결. 승인 대기 등으로 반복 실패해도 즉시 재시도하지 않도록 간격을 늘린다.
    private func reconnectLater(_ reason: String) {
        guard target != nil else { return }
        if onCandidate { return dropCandidate(reason) }
        let delay = retryDelay
        retryDelay = min(retryDelay * 2, 60)
        close("\(reason) → \(Int(delay))초 후 재시도", scanAfter: delay)
    }

    private func close(_ reason: String, scanAfter delay: TimeInterval) {
        guard let p = target else { return }
        note(reason)
        target = nil
        resetLink()
        state = .waiting
        scanDelay = delay
        guard p.state != .disconnected else { return finishClose() }
        closing = p
        central.cancelPeripheralConnection(p)
        // 연결 대기 중 취소는 콜백이 온다는 보장을 확인하지 못해 5초 상한을 둔다.
        arm(5) { $0.finishClose() }
    }

    private func finishClose() {
        closing = nil
        timer?.invalidate()
        if scanDelay > 0 { arm(scanDelay) { $0.scan() } } else { scan() }
    }

    private func resetLink() {
        timer?.invalidate()
        discovering = nil
        rediscovered = false
        tx = nil; rx = nil
        reassembler.reset()
        endBatch()
        verifier = nil
        offeredKey = nil
        onCode?(nil)
    }

    private func arm(_ seconds: TimeInterval, _ action: @escaping (BLEClient) -> Void) {
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: seconds, repeats: false) { [weak self] _ in
            if let self { action(self) }
        }
    }

    // MARK: 시험 배치 (한 번에 하나)

    func requestDummies(n: Int, size: Int, text: String) {
        guard state == .connected, batch?.finished ?? true else { return }
        guard send(["v": 1, "t": "SEND", "ts": epochMs(), "n": n, "size": size, "text": text]) else { return }
        batch = Batch(expected: n)
        note("시험 요청 \(n)개 · \(size)B · \(text)")
        armBatchDeadline()
    }

    @discardableResult
    private func send(_ json: [String: Any]) -> Bool {
        guard let p = target else { return false }
        msgId &+= 1
        // .withResponse 최대값은 long write(prepare/execute)를 포함하므로 쓰지 않는다.
        // .withoutResponse 최대값 = ATT MTU − 3 → 조각 하나가 단일 ATT Write에 들어간다.
        guard let data = try? JSONSerialization.data(withJSONObject: json),
              let frames = Frame.split(data, msgId: msgId,
                                       maxValueLength: p.maximumWriteValueLength(for: .withoutResponse))
        else { return false }
        pendingFrames = frames
        writeNextFrame()
        return true
    }

    /// didWrite 응답을 받을 때마다 다음 조각 하나만 보낸다.
    private func writeNextFrame() {
        guard let p = target, let rx, !pendingFrames.isEmpty else { return }
        p.writeValue(pendingFrames.removeFirst(), for: rx, type: .withResponse)
    }

    /// 마지막 조각 수신(또는 요청) 후 5초 동안 아무것도 오지 않으면 배치를 끝낸다.
    /// 늦게 온 DUMMY를 다음 배치와 구분할 ID가 없으므로 연결도 새로 맺는다.
    private func armBatchDeadline() {
        batchTimer?.invalidate()
        batchTimer = Timer.scheduledTimer(withTimeInterval: 5, repeats: false) { [weak self] _ in
            self?.reconnectLater("시험 응답 없음")
        }
    }

    private func endBatch() {
        batchTimer?.invalidate()
        batchTimer = nil
        pendingFrames = []
        guard var b = batch, !b.finished else { return }
        b.finished = true
        batch = b
        note("시험 종료: 수신 \(b.received)/\(b.expected), 누락 \(b.missing), 중복 \(b.duplicates)")
    }

    // MARK: 수신

    private func handle(_ data: Data) {
        // AUTH를 보낸 뒤에는 서명 없는 메시지로 돌아가는 길이 없다.
        if verifier != nil {
            guard let message = verifier?.open(data) else { return reconnectLater("등록한 Galaxy의 메시지가 아님") }
            return handleVerified(message)
        }
        guard state == .handshaking, case .hello(_, let relink, let key) = Inbound(data) else {
            return reconnectLater("잘못된 첫 메시지")
        }
        if relink {
            timer?.invalidate()
            reusedLink = true  // 정리 중인 옛 링크를 다시 쓰지 않고 반드시 스캔한다
            // 즉시 재연결은 한 번만. 요청이 반복되면 간격을 늘려 쉬지 않고 재연결하는 것을 막는다.
            if relinked { return reconnectLater("새 연결 요청 반복") }
            relinked = true
            return close("서비스 위치 변경 확인 → 새로 연결", scanAfter: 0)
        }
        switch (registered, key) {
        case (let galaxy?, nil):
            authenticate(galaxy.key)  // 연결 때 건 30초 기한은 첫 서명 메시지까지 유지한다
        case (_?, _?):
            refuse("Galaxy가 새 등록을 요구함")
        case (nil, let key?):
            timer?.invalidate()
            offeredKey = key
            state = .confirming
            onCode?(GalaxyKey.fingerprint(key))
        case (nil, nil):
            failRegistration(.ownedElsewhere, "Galaxy에 기존 등록이 있음")
        }
    }

    private func handleVerified(_ message: Inbound) {
        switch (state, message) {
        case (.handshaking, .ready(let missed)), (.confirming, .ready(let missed)):
            if state == .confirming {
                guard let p = target, let key = offeredKey else { return }
                guard Date() < registerUntil else { return failRegistration(.unregistered, "등록 시간이 지남") }
                registered = Galaxy(id: p.identifier, key: key)
                UserDefaults.standard.set(p.identifier.uuidString, forKey: "galaxy")
                UserDefaults.standard.set(key, forKey: "galaxyKey")
                registerTimer?.invalidate()
                registering = false
                offeredKey = nil
            }
            if let galaxy = registered, let p = target, galaxy.id != p.identifier {
                registered = Galaxy(id: p.identifier, key: galaxy.key)
                UserDefaults.standard.set(p.identifier.uuidString, forKey: "galaxy")
                note("Galaxy 식별자 갱신")
            }
            timer?.invalidate()
            rejectedCandidates.removeAll()
            retryDelay = 2
            reusedLink = false
            directTried = false
            relinked = false
            self.missed = missed
            state = .connected
            note("연결됨 (등록한 Galaxy 확인)")
        case (.connected, .notify(let app, let title, let body)):
            onNotify?(app, title, body)
        case (.connected, .dummy(let seq, let ts, let body)):
            if var b = batch, !b.finished {
                b.record(seq: seq, latencyMs: epochMs() - ts)
                batch = b
                if b.received == b.expected { endBatch() }
            }
            onDummy?(seq, body)
        default:
            reconnectLater("순서가 맞지 않는 메시지")
        }
    }

    private func note(_ s: String) {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        log = Array((log + ["\(f.string(from: Date()))  \(s)"]).suffix(5))
        Self.logger.notice("\(s, privacy: .public)")  // 상태 문구만 남긴다(알림 내용 없음). 잠자기 뒤 문제를 볼 수 있게 디스크에 남는 notice로 쓴다
    }

    /// 디스크에 남는 기록에는 자유 형식 설명 대신 오류 종류와 번호만 쓴다.
    private static func code(_ error: Error?) -> String? {
        error.map { let e = $0 as NSError; return "\(e.domain) \(e.code)" }
    }

    private func epochMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}

extension BLEClient: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ c: CBCentralManager) {
        switch c.state {
        case .poweredOn: scan()
        case .unauthorized: lostRadio(.unauthorized)
        default: lostRadio(.off)
        }
    }

    /// 무선이 꺼지면 기존 기기 객체를 더 쓰지 않고, 켜진 뒤 다시 찾는다.
    private func lostRadio(_ s: State) {
        target = nil
        closing = nil
        resetLink()
        state = s
    }

    func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral,
                        advertisementData: [String: Any], rssi: NSNumber) {
        guard state == .scanning, target == nil, allowed(p) else { return }
        c.stopScan()
        reusedLink = false
        directTried = false
        note("Galaxy 발견 (RSSI \(rssi))")
        adopt(p)
    }

    func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) {
        guard p === target else { return }
        resetLink()
        state = .handshaking
        // 연결부터 HELLO까지 일회성 기한. 페어링 확인 창을 누를 시간을 포함한다.
        arm(30) { $0.reconnectLater("보안 연결 확인 시간 초과") }
        p.discoverServices([Self.service])
    }

    func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        if p === closing { return finishClose() }
        guard p === target else { return }
        reconnectLater("연결 실패: \(Self.code(error) ?? "-")")
    }

    func centralManager(_ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        if p === closing { return finishClose() }
        guard p === target else { return }
        if state == .connected {
            resetLink()
            note("끊김: \(Self.code(error) ?? "정상 종료") → 범위에 돌아오면 자동 연결")
            directTried = !onCandidate  // 같은 저장 식별자에 이미 대기 연결을 건다
            connect(p)  // OS 대기 연결
        } else {
            reconnectLater("연결 확인 전 끊김")  // 즉시 재시도 루프 방지
        }
    }
}

extension BLEClient: CBPeripheralDelegate {
    /// Pinco GATT 서비스 변경. Galaxy 앱이 재시작돼도 무선 링크가 남으면 끊김 콜백이 오지 않으므로 여기서 다시 연결한다.
    func peripheral(_ p: CBPeripheral, didModifyServices invalidated: [CBService]) {
        guard p === target, invalidated.contains(where: { $0.uuid == Self.service }) else { return }
        if state == .handshaking, verifier == nil, !rediscovered, discovering != nil || tx != nil {
            // 옛 handle로 진행하던 중이다. 끊지 않고 같은 연결에서 새 handle을 읽는다. 30초 기한은 그대로 둔다.
            // AUTH를 보낸 뒤에는 서명 없는 HELLO를 다시 받지 않도록 아래에서 다시 연결한다.
            // 서비스 탐색이 이미 진행 중이면 응답을 구분할 수 없으므로 겹치지 않게 아래에서 다시 연결한다.
            rediscovered = true
            discovering = nil
            tx = nil; rx = nil
            reassembler.reset()
            return p.discoverServices([Self.service])
        }
        reconnectLater("Pinco 서비스 변경됨")
    }

    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard p === target, state == .handshaking else { return }
        guard error == nil, let s = p.services?.first(where: { $0.uuid == Self.service })
        else { return reconnectLater("Pinco 서비스 없음") }
        discovering = s
        p.discoverCharacteristics([Self.txUUID, Self.rxUUID], for: s)
    }

    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        guard p === target, state == .handshaking, s === discovering else { return }
        discovering = nil
        tx = s.characteristics?.first { $0.uuid == Self.txUUID }
        rx = s.characteristics?.first { $0.uuid == Self.rxUUID }
        guard error == nil, let tx, rx != nil else { return reconnectLater("Pinco 특성 없음") }
        p.setNotifyValue(true, for: tx)
    }

    func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor ch: CBCharacteristic, error: Error?) {
        guard p === target, ch === tx else { return }
        if let error {
            // Galaxy가 등록하지 않은 Mac으로 거절했다. 반복해서 연결하지 않고 사용자를 기다린다.
            if (error as? CBATTError)?.code == .insufficientAuthorization {
                if registered != nil { return refuse("Galaxy가 등록하지 않은 Mac으로 거절함") }
                return failRegistration(.ownedElsewhere, "Galaxy에 기존 등록이 있음")
            }
            return reconnectLater("구독 거절: \(Self.code(error) ?? "-")")
        }
        if !ch.isNotifying { return reconnectLater("구독 해제됨") }
        note("구독 성공, Galaxy 응답 대기")
    }

    func peripheral(_ p: CBPeripheral, didUpdateValueFor ch: CBCharacteristic, error: Error?) {
        guard p === target, ch === tx else { return }
        if let error { return reconnectLater("수신 오류: \(Self.code(error) ?? "-")") }
        guard let v = ch.value else { return }
        batchTimer?.fireDate = Date(timeIntervalSinceNow: 5)  // 긴 메시지는 조각이 오는 동안 기한을 늘린다
        if let m = reassembler.accept(v) { handle(m) }
    }

    func peripheral(_ p: CBPeripheral, didWriteValueFor ch: CBCharacteristic, error: Error?) {
        guard p === target, ch === rx else { return }
        if let error {
            return reconnectLater("요청 거절: \(Self.code(error) ?? "-")")
        }
        writeNextFrame()
    }
}
