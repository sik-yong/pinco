# Pinco MVP 설계 검토

2026-12-18 · 사용자 승인 전 · 기준 커밋 `bffee36`, 브랜치 `yongsik/attach-to-existing-session`

## 요구사항과 비목표

- 이 저장소에서 Galaxy S26 Ultra 한 대와 M2 Pro Mac 한 대를 위한 개인용 Pinco를 개발한다. 두 기기 사이의 데이터 경로는 BLE로 확정한다. 로컬 Wi-Fi, 인터넷 중계, 서버, 계정, 별도 DB는 범위에서 제외한다.
- 핵심은 Mac에서 일반 SMS의 본문까지 확인하는 것이다. 카카오톡과 허용 앱의 새 알림도 Android가 제공하는 범위에서 표시한다. 폰 화면이 잠겨 있을 때도 수신한다. 앱 허용 목록의 초깃값은 비워 두고, Mac에서 연결 상태와 알림 권한 문제를 확인하고 페어링을 해제할 수 있게 한다. 백그라운드 Galaxy의 자원과 배터리 사용량 최소화를 우선한다.
- 초기 등록은 두 기기를 사용자가 직접 확인한다. 이후 Mac 로그인 시 실행하는 옵션을 제공하고, 정상 실행 중 거리 이탈·Mac 잠자기에서 돌아오면 자동 연결한다. Mac 자동 실행에는 OS 로그인 항목을 쓴다. [Apple SMAppService.mainApp](https://developer.apple.com/documentation/servicemanagement/smappservice/mainapp)
- 답장, 알림 삭제 동기화, 과거 알림 조회, 앱 자체 알림 내역, 인증번호 복사, 클립보드, 파일, 전화, 화면 미러링, 멀티기기, 스토어 배포는 범위 밖이다. Mac 시스템 알림은 첫 줄에 `[앱]제목`, 둘째 줄에 내용을 표시하며, 누르면 Pinco의 받은 메시지 창에서 그 메시지를 연다. 이 창에는 아직 지우지 않은 메시지만 최대 20건 보이며, 오래 쌓이는 알림 내역은 만들지 않는다.

## 구현 형태

- **Android는 Kotlin 네이티브 앱으로 개발한다.** 시스템 알림 리스너, foreground service(FGS), BLE GATT가 핵심이다. 화면은 권한 안내, 페어링, 허용 앱 선택, 연결 상태로 한정한다. Java도 같은 Android API를 사용할 수 있고 Flutter와 React Native는 네이티브 모듈로 연동할 수 있다. 이 규모에서는 Kotlin으로 시스템 API를 직접 다루는 편이 연동 작업이 적고, 사용자의 Java 경험을 살릴 수 있다. [Android NotificationListenerService](https://developer.android.com/reference/android/service/notification/NotificationListenerService)
- **macOS는 Swift 메뉴바 앱으로 개발한다.** SwiftUI `MenuBarExtra`에서 상태와 설정에 접근하고, 시스템 알림을 누르면 작은 네이티브 창에 본문을 표시한다. BLE 연결 관리와 `UNUserNotificationCenterDelegate`는 앱이 소유하며, 본문 창을 닫아도 유지한다. `MenuBarExtra`로 필요한 표시·닫기 제어가 어렵다면 AppKit의 `NSStatusItem`과 `NSPopover`를 사용한다. [Apple MenuBarExtra](https://developer.apple.com/documentation/swiftui/menubarextra) · [Apple NSStatusItem](https://developer.apple.com/documentation/appkit/nsstatusitem) · [Apple NSPopover](https://developer.apple.com/documentation/appkit/nspopover)
- **웹과 PWA는 범위에서 제외한다.** Web Bluetooth는 웹 페이지가 Central로 원격 GATT Server에 연결하는 API이며 Worker에는 노출되지 않는다. Android 시스템 알림을 읽는 `NotificationListenerService`도 브라우저에서 사용할 수 없다. Electron과 Tauri는 데스크톱 앱으로 구현할 수 있으나, 단일 Mac을 위한 작은 UI에서 웹 코드 재사용 이점은 작고 연결 복구와 알림 클릭은 플랫폼별로 검증해야 한다. [Web Bluetooth 명세](https://bluetooth.spec.whatwg.org/) · [MDN Web Bluetooth](https://developer.mozilla.org/en-US/docs/Web/API/Web_Bluetooth_API)
- **양쪽은 버전이 명시된 프레임 명세와 정상·오류 테스트 벡터를 공유한다.** Kotlin과 Swift로 각 플랫폼에 필요한 코드를 작성하며 Kotlin Multiplatform은 범위에서 제외한다.

## BLE 역할과 연결 수명

| 대안 | 장점 | 먼저 확인할 리스크 |
| --- | --- | --- |
| **A. Galaxy Peripheral/GATT Server, Mac Central/GATT Client** | 폰이 알림을 characteristic 업데이트로 바로 전달한다. 스캔과 재연결을 Mac에서 맡긴다. AirSync 공개 코드에 같은 역할의 사례가 있다. | One UI 기본 설정에서 잠금·절전 중 GATT와 연결 전 광고가 유지되는지, Mac이 sleep/wake 뒤 다시 구독하는지 실측해야 한다. |
| **B. Galaxy Central/GATT Client, Mac Peripheral/GATT Server** | Android Central에는 필터 스캔의 PendingIntent와 기기 감지 등 공식 백그라운드 옵션이 있다. 폰은 Mac에 Write with Response로 알림을 쓸 수 있다. | 폰의 스캔·재연결 비용과 프로세스 종료 복구를 확인해야 한다. Mac 앱 실행·깨어 있음에 광고가 의존하므로 wake 후 재발견을 시험해야 한다. |

A를 먼저 시험한다. Galaxy의 연결 대기·연결 유지·복귀 비용을 비교하기 위해 더미 전송으로 B도 측정한다. 같은 A 코드에서 세션 수명만 바꾼 **이벤트 시 연결**도 비교한다. 이 방식은 Galaxy가 유휴 상태에 발견 신호와 연결을 모두 끄고, 새 알림이 오면 짧게 발견 신호를 내보낸다. 깨어 있는 Mac이 스캔해서 발견하면 연결·인증 후 더미를 보내고 종료한다. 매번 연결하는 비용과 Mac 스캔, 전달 누락 및 지연을 함께 잰다. 대기하는 메시지는 연결 시도 중인 이벤트로 한정하고 발견 시간이 지나면 폐기한다. 전력 차이가 측정 변동 폭 안이면 전달 지연과 복구가 안정적인 쪽을 우선한다. [Android BLE 백그라운드 가이드](https://developer.android.com/develop/connectivity/bluetooth/ble/background)

- Galaxy는 사용자가 앱 화면에서 연동을 시작할 때 `connectedDevice` foreground service를 올려 연결 관리와 GATT를 맡기는 안을 기준으로 시험한다. `BLUETOOTH_ADVERTISE`·`BLUETOOTH_CONNECT`와 별도의 알림 접근 승인이 필요하다. NotificationListenerService의 연결 상태와 BLE 상태를 따로 관리한다. 정상 재연결과 명시적 강제 종료·권한 철회·재부팅 후 수동 복구를 구분한다. 리스너 재바인딩만으로 서비스 재시작이 가능하다고 가정하지 않는다. [Bluetooth 권한](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions) · [Foreground service 유형](https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device)
- BLE의 ‘광고’는 주변 기기가 Pinco를 찾을 수 있도록 짧은 **발견 신호**를 보내는 표준 용어다. A안에서는 연결이 없을 때 `ADVERTISE_MODE_LOW_POWER`로 신호를 보내고 사용할 연결을 확보하면 중단한다. 폰은 알림 이벤트가 올 때만 전송하며 상시 heartbeat, polling, wake lock을 두지 않는다. [Android AdvertiseSettings](https://developer.android.com/reference/android/bluetooth/le/AdvertiseSettings#ADVERTISE_MODE_LOW_POWER)
- B에서 Android GATT Client는 `requestConnectionPriority(CONNECTION_PRIORITY_LOW_POWER)`로 요청할 수 있다. 요청 결과와 실제 링크 파라미터는 다를 수 있다. A에서 Android GATT Server만 사용하는 앱의 직접 요청용 공개 API는 확인하지 못했다. 지원되는 기기에서는 연결 간격·peripheral latency·supervision timeout을 기록한다. Android GATT Server의 공개 `onConnectionUpdated`는 문서상 37.2부터이므로 S26에 설치된 버전에서 사용할 수 없으면 해당 값을 미측정으로 남긴다. [Android GATT Client](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestConnectionPriority(int)) · [Android GATT Server](https://developer.android.com/reference/android/bluetooth/BluetoothGattServer) · [Android GATT Server 콜백](https://developer.android.com/reference/android/bluetooth/BluetoothGattServerCallback?authuser=485#onConnectionUpdated(android.bluetooth.BluetoothDevice,int,int,int,int))
- One UI 기본 설정으로 먼저 측정한다. 절전·딥슬립 편입이 확인되면 사용자가 앱별 정식 배터리 설정 변경을 허용한 경우 같은 시나리오를 재시험하고 추가 소모를 따로 기록한다. B에서는 필터 스캔 또는 CompanionDeviceManager의 기기 감지 및 백그라운드 서비스 시작 지원을 검토한다. 폰 배터리에 유리하다는 가설과 해당 기기·역할에서 API가 적용되는지는 각각 검증한다. [Samsung 백그라운드 사용 제한](https://www.samsung.com/us/support/answer/ANS10002534/) · [Android CompanionDeviceManager](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing)
- Mac은 등록한 기기 식별자를 재연결 힌트로 사용하고, 필요할 때 서비스 UUID로 스캔한다. Core Bluetooth의 연결 요청은 자체 타임아웃이 없으므로 취소 후 스캔으로 넘어갈 조건을 둔다. 스캔은 발견 시 중단하고, 실패 시 상한이 있는 지수 backoff로 재개한다. 대기 연결과 직접 스캔은 순차적으로 사용한다. 연결마다 서비스 탐색·보호된 구독·상대 인증이 성공하면 전송을 허용한다. 잠자기 복귀·Bluetooth 재활성화 시 연결 상태를 재확인한다. 상시 heartbeat와 wake lock의 필요성은 측정 후 판단한다. [Core Bluetooth 연결 API](https://developer.apple.com/documentation/corebluetooth/cbcentralmanager/connect%28_%3Aoptions%3A%29?changes=_2)

## GATT와 전송 확인

- 새 서비스 UUID 하나, Galaxy→Mac TX(Indicate 우선), Mac→Galaxy RX(Write with Response)로 더미 PoC를 시작한다. 별도 Device Info는 생략하고 버전을 프레임에 넣는다. RX는 PoC 응답 및 보안 세션 제어용이다.
- 버전·메시지 ID·종류·발생 시각과 필요한 알림 필드만 UTF-8 JSON으로 직렬화한다. 간단한 바이너리 헤더로 메시지 순번·조각 인덱스·전체 바이트 길이를 표현한다. Galaxy는 연결별 `onMtuChanged` 결과를 사용하고 변경 통지가 없으면 기본 ATT MTU 23에서 시작한다. 단일 indication의 값 상한은 ATT MTU에서 3바이트를 뺀 값과 플랫폼 상한 중 작은 값이며, 여기서 다시 프레임 헤더 길이를 뺀다. Mac RX는 `maximumWriteValueLength(for: .withResponse)`와 자체 프레임 제한을 참고한다. 작은 MTU에서도 동작해야 하며 UTF-8 해석은 재조립 후에만 한다. [Android GATT 콜백](https://developer.android.com/reference/android/bluetooth/BluetoothGattServerCallback) · [Apple 쓰기 길이 API](https://developer.apple.com/documentation/corebluetooth/cbperipheral/maximumwritevaluelength(for:))
- 연결당 메시지 하나를 직렬 처리하고 `onNotificationSent`를 확인한 뒤 다음 조각을 보낸다. 수신 상한은 PoC 제안 4 KiB, 조립 타임아웃은 5초로 시작한다. 송신 전에 본문을 유효한 UTF-8 경계에서 줄이고 JSON으로 다시 인코딩한다. 길이·순번이 잘못됐거나 지원하지 않는 버전은 폐기하고, 연결이 끊기면 미완성 조각과 대기 큐를 비운다. 연결 중에는 짧은 수명의 메모리 큐만 두고 오래된 이벤트는 만료시킨다. 오프라인 중 알림과 큐 초과는 본문 없이 카운트한다. [Android GATT 콜백](https://developer.android.com/reference/android/bluetooth/BluetoothGattServerCallback)
- Indication 확인은 ATT 수신 확인이다. Mac 재조립과 `UNUserNotificationCenter.add` 결과를 각각 기록해 유실 지점을 파악한다. 시스템 요청 수락과 실제 배너 표시는 별개다. PoC에서 누락 원인과 지연을 측정한 뒤, 메시지 단위 ACK가 필요한 경우에만 요청 수락을 ACK 경계로 쓰고 같은 ID의 제한적 재시도와 중복 제거를 함께 설계한다. ACK 없이도 단일 프로세스 내 동일 ID의 반복 게시를 막는다. [Android GATT Server](https://developer.android.com/reference/android/bluetooth/BluetoothGattServer) · [Android GATT characteristic](https://developer.android.com/reference/android/bluetooth/BluetoothGattCharacteristic) · [Apple UserNotifications](https://developer.apple.com/documentation/usernotifications)

## 최초 등록과 개인정보

- 최초 등록은 사용자가 직접 시작하는 짧은 창에서만 허용한다. Galaxy 쪽에서는 RX와 TX 구독 descriptor(CCCD)에 암호화 및 중간자 보호가 필요한 권한을 걸고, 등록한 Mac에서 승인된 구독에만 더미를 보낸다. Mac 쪽에서는 등록한 Galaxy의 송신임을 확인할 수 있어야 한다. BLE 주소, 광고명, UUID, bond 여부는 단독 신뢰 근거로 사용하지 않는다. 이러한 권한과 두 OS 조합에서 실제로 어떤 페어링 방식이 선택되는지, 연결마다 상대와 암호화를 확인할 수 있는지 더미로 검증한다. [Android characteristic 권한](https://developer.android.com/reference/android/bluetooth/BluetoothGattCharacteristic) · [Android descriptor 권한](https://developer.android.com/reference/android/bluetooth/BluetoothGattDescriptor)
- 인증된 OS 페어링을 입증하기 어렵다면 본문을 보내기 전에 설계를 다시 검토한다. 대안은 사용자가 두 기기에서 확인한 장기 신원에 묶이는 표준 보안 세션이다. 검증된 구현의 양 플랫폼 지원과 신원 등록 UX를 확인한 후 채택한다. 어설픈 자체 암호 설계를 기본 기능으로 두지 않는다.
- 미등록 기기, 재연결 시 신원 불일치, 페어링 해제에 실패하면 본문 전송을 막는다. 해제 시 저장한 앱 자격정보와 대기 데이터를 비우고 연결을 종료한다. OS bond 잔존과 앱 등록 해제 뒤 접근 차단은 별도로 검증한다. 앱 자격정보를 쓸 경우 Android Keystore와 Mac Keychain을 사용한다.
- 발견 신호에는 알림 내용과 인증정보를 넣지 않는다. 앱은 본문을 영구 저장하거나 로깅하지 않는다.

## Mac 알림과 본문 표시

- **결정 변경(2026-12-21, 사용자):** 배너와 알림 센터 카드의 첫 줄에 `[앱]제목`, 둘째 줄에 내용을 표시한다. 이전에는 제목만 표시해 본문이 OS 알림 저장소로 가지 않게 했다. 이제 내용이 OS 알림 저장소에 들어가고 배너·잠금 화면에 보일 수 있다. Pinco는 보관함에서 본문을 지울 때 같은 알림 카드도 지우며, 종료할 때와 시작할 때 남은 카드를 모두 지운다. OS 저장소에서 완전히 지워지는 시점은 보장하지 못한다. `userInfo`에는 본문을 넣지 않는다.
- 알림을 누르면 `UNUserNotificationCenterDelegate`의 `userNotificationCenter(_:didReceive:withCompletionHandler:)`에서 알림 ID를 얻어 Pinco의 메뉴바 팝오버나 작은 창에 본문을 표시한다. MacOSX27.3 SDK의 `UNUserNotificationCenter.h`에서 macOS 10.14 이상 선언을 확인했다.
- Pinco는 본문을 프로세스 메모리에 알림 ID를 키로 보관하고 파일로 저장하지 않는다. 최초 열람 후 5분이 지나면 삭제하고 화면에서도 없앤다. 남은 메시지가 없으면 창도 닫는다. **결정(2026-12-21, 사용자):** 알림을 누르면 왼쪽에 남은 메시지 목록, 오른쪽에 누른 메시지를 보여 준다. 목록에는 앱 이름·제목·받은 시각만 두며, 목록에서 고른 메시지만 열람한 것으로 본다. 메뉴의 **받은 메시지 보기**로도 연다. 재열람으로 기한을 연장하지 않는다. 한 번도 열지 않은 본문은 Mac 수신 후 1시간이 지나면 삭제한다. 삭제 후 같은 알림을 누르면 만료 안내를 표시한다.
- 열람·미열람을 합쳐 최대 20건을 보관한다. 상한을 넘으면 수신 시각이 가장 오래된 미열람 본문부터 제거한다. 20건을 모두 열람했다면 가장 먼저 만료될 본문을 제거한다. Mac의 본문 보관은 Galaxy에서 연결이 끊긴 동안의 알림 대기 정책과 별개다.
- 시스템 잠자기, 디스플레이 잠자기, 사용자 세션 전환 시 열린 본문 창을 닫고 복귀 때 자동으로 열지 않는다. 미열람 본문은 보관 한도 안에서 유지한다. 공개 `NSWorkspace` 이벤트를 사용한다. 2026-12-21 대상 Mac에서 화면만 잠갔을 때는 `NSWorkspace` 이벤트가 오지 않고 distributed notification `com.apple.screenIsLocked`만 왔다. **결정(2026-12-21, 사용자):** 화면을 잠그면 본문 창을 닫는다. 이를 위해 문서에 없는 이 신호를 창을 닫는 데만 쓴다. 공개 이벤트인 창 가려짐은 다른 창이 덮을 때도 본문 창을 닫으므로 쓰지 않는다. 신호가 오지 않으면 5분 기한이 창을 닫는다. [Apple NSWorkspace](https://developer.apple.com/documentation/appkit/nsworkspace)
- 페어링 해제, 로그아웃, 전원 끄기, Pinco 종료 시 본문을 모두 즉시 비운다. Galaxy의 등록 거절이나 등록 불일치는 서명으로 확인할 수 없는 신호이므로 연결만 멈추고 본문은 보관 기한대로 지운다. 앱을 재시작하면 본문이 사라지는 것은 의도된 동작이다. 메뉴바의 **지금 모두 지우기**는 Mac에 임시 보관 중인 본문을 모두 비우고 열린 본문 창을 닫는다. 화면 공유 자동 감지는 MVP 범위에서 제외한다.
- `UNNotificationContentExtension`은 SDK상 macOS 11 이상을 지원하지만, 검토한 방식은 본문을 시스템 알림의 `userInfo`로 넘겨 OS 알림 저장소에 포함시키고 별도 확장 target이 필요하다. 대상 Mac에서 펼침 동작도 미검증이어서 채택하지 않았다. 같은 SDK에서 `hiddenPreviewsBodyPlaceholder`는 iOS 전용임을 확인했다.

## OTP 범위

Android 15부터 OTP로 감지된 알림의 원문은 신뢰되지 않은 NotificationListenerService에 노출되지 않는다. 공식 문서는 신뢰된 컴패니언 예외를 설명한다. 일반 Pinco 설치와 사용자 알림 접근 승인에 예외가 적용된다는 근거는 현재 없다. Android 17은 SMS 직접 접근 경로에서 WebOTP 형식까지 보호 범위를 넓히고, API 37 이상을 타깃으로 하면 표준 SMS의 OTP에도 추가 제한을 적용한다. 이는 알림 리스너 경로와 별개다. [Android 15 OTP](https://developer.android.com/about/versions/15/behavior-changes-all#otp-redaction) · [Android 17 SMS 보호](https://developer.android.com/about/versions/17/behavior-changes-all#sms-otp-protection) · [Android 17 타깃 변경](https://developer.android.com/about/versions/17/behavior-changes-17)

`DEVICE_PROFILE_COMPUTER`에는 별도 권한이 필요하고 `RECEIVE_SENSITIVE_NOTIFICATIONS`는 서명·사전설치·지정 서명자·역할 기반으로 보호된다. 이 BLE 기기 등록으로 두 권한이 부여된다고 가정하지 않는다. [AssociationRequest](https://developer.android.com/reference/android/companion/AssociationRequest#DEVICE_PROFILE_COMPUTER) · [Android Manifest 권한](https://developer.android.com/reference/android/Manifest.permission#RECEIVE_SENSITIVE_NOTIFICATIONS)

OTP는 MVP 보장 범위에서 제외한다. 일반 SMS·카카오톡 확인 단계에서 필요한 경우 테스트 OTP의 수신 없음·가림·원문 노출을 폰에서만 분류한다. Android·One UI·보안 패치, SMS 앱, target SDK를 함께 기록한다. 가려진 내용은 그대로 처리하며 OTP 확보용 권한이나 경로를 추가하지 않는다.

## 대상 환경과 플랫폼 제약

- 테스트 대상 Galaxy S26 Ultra(SM-S948N)는 ADB에서 Android 17(API 37), One UI 9.0, 보안 패치 2026-12-05로 확인했다. Android 17의 시스템 재페어링 동작이 이 기기에 적용되는지 PoC에서 확인한다. Mac은 M2 Pro, macOS 27.2.1, Xcode 27.3이며, 로컬에서 Gatekeeper 활성 및 MDM 미등록 상태를 확인했다. Mac 무료 Apple ID 서명으로 설치한 앱의 장기 실행과 Core Bluetooth의 백그라운드 동작 조건은 미확인이다.
- 검토한 Android 16·17 변경 문서에서 일반 문자 알림의 `NotificationListenerService` 수신을 원천적으로 금지하는 새 조항은 발견하지 못했다. BLE 스캔은 너무 잦은 시작 시 `SCAN_FAILED_SCANNING_TOO_FREQUENTLY`로 실패할 수 있으므로 반복 재시작에는 상한과 대기 시간을 둔다. Android Peripheral의 화면 꺼짐·Doze 중 발견 신호와 GATT 유지, Samsung 절전 목록에서의 FGS 생존은 실측한다. [Android 16 변경](https://developer.android.com/about/versions/16/behavior-changes-all) · [Android 17 변경](https://developer.android.com/about/versions/17/behavior-changes-all) · [Android ScanCallback](https://developer.android.com/reference/android/bluetooth/le/ScanCallback#SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
- Android 16은 기존 bond로 재인증이 실패하면 링크를 끊고 로컬 bond를 유지한 채 시스템 재페어링 안내를 표시한다. `ACTION_KEY_MISSING`과 `ACTION_ENCRYPTION_CHANGE`를 복구 시험에서 관찰한다. Android 17은 시스템이 재페어링을 시도하고 `EXTRA_PAIRING_CONTEXT`를 제공한다. `ACTION_KEY_MISSING`은 이 시도가 실패할 때 전달된다. Pinco의 상대 인증과 암호화가 다시 확인될 때까지 전송은 중지한다. [Android 16 bond 손실](https://developer.android.com/about/versions/16/behavior-changes-all#improved-bond-loss-handling) · [Android BluetoothDevice](https://developer.android.com/reference/android/bluetooth/BluetoothDevice) · [Android 17 재페어링](https://developer.android.com/about/versions/17/behavior-changes-all#autonomous-re-pairing-for-bluetooth-bond-losses)
- 스토어 밖 설치에서 알림 접근이 ‘제한된 설정’으로 막힐 수 있다. 이 경우 신뢰하는 Pinco 빌드인지 사용자가 확인하고 OS의 앱 정보에서 ‘제한된 설정 허용’을 선택할 수 있다. ADB·Android Studio 설치 시 해당 화면이 필요한지는 Galaxy에서 확인한다. Google의 개발자 인증 도입은 2026년 12월 현재 브라질·인도네시아·싱가포르·태국의 참여 스토어에서 시작됐으며, 한국을 포함한 전 세계 적용은 2027년부터 단계적으로 확대된다. Google은 미등록 앱의 ADB 설치 경로를 안내한다. 설치 가능 여부와 알림 접근 승인은 별도다. [Android 제한된 설정](https://support.google.com/android/answer/12623953) · [Google 개발자 인증 확대](https://developer.android.com/blog/posts/android-developer-verification-2027) · [Google ADB 설치 안내](https://developer.android.com/blog/posts/android-developer-verification-building-a-safer-ecosystem-together)
- `connectedDevice`는 현재 문서의 유형별 백그라운드 실행 시간 제한과 Android 15의 `BOOT_COMPLETED` 시작 금지 유형 목록에 포함되지 않는다. Android 12 이상에서 백그라운드 시작 제한은 따로 적용되며, 알림 리스너 접근은 문서상 예외에 포함되지 않는다. 사용자가 앱의 배터리 최적화를 껐거나 필요한 권한을 선언한 CDM 연동 등 해당 예외가 적용될 수 있다. 기본 PoC는 사용자가 앱 화면에서 서비스를 시작하는 경로로 진행한다. [FGS 시간 제한](https://developer.android.com/develop/background-work/services/fgs/timeout) · [Android 15 부팅 시작 제한](https://developer.android.com/about/versions/15/behavior-changes-15) · [FGS 백그라운드 시작 제한](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)

### CompanionDeviceManager 도입 검토

CDM은 별도 결정으로 남긴다. 백그라운드 서비스 재시작과 기기 감지에 실효성이 있는지 먼저 본다. B의 `requestConnectionPriority`는 문서상 해당 상대 기기에 기존 CDM 연동이 있으면 연동된 앱이나 특권 앱의 요청으로 제한될 수 있으므로, 설치 OS와 target SDK에서 실제 적용 여부를 확인한다. 공식 OTP 문서가 신뢰된 컴패니언 예외를 설명하지만 일반 Pinco 연동에 적용된다는 근거는 없다. CDM 도입 판단은 연결 복구와 전력에 근거한다. [Android CDM](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing) · [Android 연결 우선순위](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestConnectionPriority(int)) · [Android OTP 가림](https://developer.android.com/about/versions/15/behavior-changes-all#otp-redaction)

## 실기기 PoC와 판단 기준

| 단계 | 시험과 제안 기준 |
| --- | --- |
| 기기 및 기본 경로 | Galaxy 빌드·One UI·보안 패치·target SDK와 ADB·Android Studio 설치 후 알림 접근 상태, macOS 빌드·권한을 기록한다. Wi-Fi와 모바일 데이터가 꺼진 상태에서 더미 왕복이 동작해야 한다. |
| 데이터 | 잠긴 Galaxy·깨어 있는 Mac에서 더미 100건, 짧은 버스트, 한글/이모지·작은 MTU·상한 근처 데이터·조각 중 단절을 시험한다. 정상 연결 구간 100건에서 누락·중복·손상 0건을 목표로 한다. 전송 큐 진입부터 수신 또는 게시 요청까지 p50/p95를 각각 재고, 기기 간 시간차를 기록한다. 초안 목표 p95 2초 이내. |
| 재연결 | 거리 이탈, Mac sleep/wake, 양쪽 Bluetooth off/on을 각각 5회, Mac 앱 재실행 및 Galaxy 화면 잠금 상태도 시험한다. 원인이 해소된 시점부터 인증과 구독 완료까지 잰다. 초안 목표 정상 복구 각각 5/5, 30초 이내. 강제 종료·재부팅·권한 철회에서는 상태 안내와 명시적 복구를 확인한다. 한쪽에서만 bond를 지운 경우에는 시스템 안내와 암호화 상태, 재인증 전 전송 차단 및 승인 후 복구 여부를 확인한다. |
| 지속과 전력 | Galaxy 기본 설정에서 Pinco 미실행 기본선, A 유지 연결, A 이벤트 시 연결, B를 비교한다. 위치·거리·LTE·화면 사용·시간당 알림 건수를 맞춰 각 8시간을 반복하고, 연결 대기와 연결 후 유휴를 구분해 배터리 변화·Galaxy 앱별 배터리 통계·연결 및 콜백 횟수를 함께 기록한다. 초안 목표 8시간당 추가 2%p 이내이며 기본선 변동 폭이 비슷하면 반복 후 판정한다. Mac sleep, 이어폰·키보드 동시 사용, 수일간 앱을 열지 않은 뒤 절전 편입과 복구도 시험한다. |
| 보안과 실제 알림 | 암호화하지 않은 상태의 구독 시도가 거부되고 알림 데이터가 전송되지 않는지 더미로 확인한다. 미등록 기기와 등록 해제된 기기를 거절하고, 정상 재등록·재연결에서 등록한 기기만 인증하는지 확인한다. 2026-12-21 폰과 Mac만으로 한 시험(한쪽 등록 해제, Mac bond 삭제, 가짜 확인 키, Galaxy Bluetooth off/on)을 통과한 뒤 사용자 결정으로 실제 제목·본문 전송을 켰다. 같은 날 별도 기기(Lenovo TB320FC, Android 15)로 한 시험도 통과했다: 페어링하지 않은 구독은 페어링 단계에서 막혔고, 페어링만 한 구독은 0x08로 거절됐다. 태블릿이 접속해 있어도 Mac은 정상 연결됐고 문자는 Mac에만 왔다. 등록 대기 중인 태블릿의 Pinco에는 Mac이 연결됨으로 바뀌지 않았다. 카드가 `[앱]제목`과 내용으로 보이고 만료·모두 지우기·종료 때 알림 센터에서 사라지는지, 잠금 화면의 내용 표시가 macOS 미리보기 설정을 따르는지, 알림을 누르면 해당 본문만 열리는지 확인한다. 최초 열람 후 5분 내 다시 열어도 삭제 시점이 유지되는지, 5분이 지난 알림을 누르면 만료 안내가 표시되는지, 앱 재시작 뒤 본문이 복원되지 않는지 확인한다. 통과 후 일반 SMS와 카카오톡으로 흐름을 재확인한다. |
| Mac 본문 보관 | 재열람해도 최초 열람 후 5분에 삭제되고 열려 있던 창이 닫히는지, 미열람 본문이 1시간 후 만료되는지, 20건 초과 시 가장 오래된 미열람부터 제거되는지 확인한다. 잠자기·디스플레이 잠자기·세션 전환 시 열린 창이 닫히고 복귀 후 자동으로 열리지 않는지 확인한다. 화면만 잠갔을 때도 창이 닫히는지 macOS를 올릴 때마다 다시 확인한다. 전체 삭제 조건과 메뉴바의 **지금 모두 지우기**를 더미 본문으로 확인한다. |

위 수치는 사용자가 조정할 제안 기준이다. 정상 크기 알림과 상한 근처 프레임의 지연은 따로 보고한다. 보안 기준을 입증하지 못하면 더미 단계에서 멈춘다. 예외로 S26–Mac 개인 사용에 한해 사용자 승인으로 실제 본문을 켰고, 미등록 기기(태블릿) 거절 시험은 같은 날 통과했다. BLE·페어링 확인을 먼저 하고 일반 SMS 본문과 카카오톡 표시가 이어지는지 본다.

## 선행 구현과 증거

| 출처 | 참고 범위 | 확인 상태 |
| --- | --- | --- |
| AirSync [Android GATT](https://github.com/sameerasw/airsync-android/blob/main/app/src/main/java/com/sameerasw/airsync/data/ble/BleGattServer.kt), [Android 전송 브리지](https://github.com/sameerasw/airsync-android/blob/main/app/src/main/java/com/sameerasw/airsync/data/ble/BleTransportBridge.kt), [Mac Central](https://github.com/sameerasw/airsync-mac/blob/main/airsync-mac/Core/BLE/BLECentralManager.swift) | 같은 BLE 역할, characteristic 전송, 조각화 | 이번 검토에서 Android의 Notify 전송과 알림 필드 조각화 호출, Mac의 서비스 UUID 스캔을 공개 소스에서 확인했다. 대상 실기기 동작, 인증 강도, 배터리는 미검증이다. |
| KDE Connect [알림 리스너](https://github.com/KDE/kdeconnect-android/blob/master/src/main/java/org/kde/kdeconnect/plugins/notifications/NotificationReceiver.kt), [SMS 플러그인](https://github.com/KDE/kdeconnect-android/blob/master/src/main/java/org/kde/kdeconnect/plugins/sms/SMSPlugin.kt) | 알림 수집과 SMS 조회 기능의 경계 | 핸드오프의 코드 조사 결과다. Mac BLE 호환 및 OTP 접근은 실증하지 않았다. |
| Mydroid [공개 프로토콜](https://github.com/Whiteboxx-ai/mydroid/blob/main/protocol/PROTOCOL.md) | 연결 복구와 메시지 구조 | 공개 문서의 Wi-Fi/TCP 설계 사례다. Pinco의 BLE 동작 증거로 사용하지 않는다. |

공개 프로젝트는 설계 참고용이다. 상용 앱의 소개 문구와 OTP 복사 광고는 실기기 검증 근거가 아니다. Pinco 코드·빌드·실기기 측정은 승인 후 수행한다.

## Codex와 Claude 상호 검토 결과

| 쟁점 | 양측 의견과 반영 결과 |
| --- | --- |
| 역할과 배터리 | 두 초안 모두 A와 Indicate로 시작한다는 데 일치했다. Claude는 B의 필터 스캔·기기 감지, 저전력 연결 요청, A의 이벤트 시 연결을 제안했다. 더미에서 전력과 알림 지연을 같이 비교한다. 이벤트 시 연결의 기대 전력 절감이나 지연은 실측 전 가설이다. One UI 예외는 별도 실험 조건이며 MVP 기본값은 미정이다. |
| 오프라인 알림 | Claude는 재연결 직전 알림을 보존하도록 메모리 전용 약 2분 큐를 제안했다. Codex는 그동안 온 알림이 빠진다는 비용을 인정한다. TTL은 민감한 본문의 지연 표시를 막아주지 않고 재연결 때 전송이 추가되므로 전력 영향도 단정하기 어렵다. 더미 PoC는 오프라인 재전송 없이 유실을 계측한다. **결정(2026-12-21, 사용자):** 연결이 끊긴 동안 온 알림은 Galaxy에 보존하지 않고 재연결 후에도 보내지 않는다. 본문 없는 카운트만 유지한다. |
| 상대 인증 | Claude의 Android 보호 CCCD/RX 시험과 방향별 검증은 반영했다. 해당 권한이면 LE Secure Connections의 숫자 비교가 강제된다는 주장에는 문서 근거가 부족하다. Claude는 가짜 Galaxy 알림을 초기 MVP의 잔여 위험으로 두고 필요 시 HMAC을 제안했다. Codex는 실제 본문 단계에서 송신 기기 인증도 요구한다. HMAC 하나로는 최초 키 교환, 재전송, 기기 해제가 해결되지 않으므로 보안 세션 대안은 별도 판단으로 남긴다. |
| 진행 순서 | Claude가 처음에는 OTP 우선 관찰을 제안했다. 사용자가 일반 문자 본문이 핵심이라고 정정한 뒤 Claude가 제안을 철회했다. BLE 더미 PoC부터 하고 OTP는 선택적 관찰로 둔다. |

사용자 승인이 필요한 범위는 첫 더미 PoC다. Galaxy 전력·복구 측정 뒤 BLE 역할과 CDM 도입 여부를 정한다. Mac 본문 보관 정책은 최초 열람 후 5분, 미열람 시 수신 후 1시간, 최대 20건으로 확정했다. Galaxy는 연결이 끊긴 동안의 알림을 보존·재전송하지 않는다. 프레임 상한·ACK 도입 및 재시도·페어링 방식은 측정과 안전 확인 뒤 확정한다.
