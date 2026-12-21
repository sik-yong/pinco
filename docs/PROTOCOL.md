# Pinco BLE 프로토콜 — PoC v1

상태: 더미 PoC용 초안. 실제 알림 필드는 PoC 통과 후 추가한다. 이 문서가 Android(Kotlin)와 macOS(Swift) 구현의 유일한 계약이다.

## 원칙: 자원 최소화
- 이벤트가 있을 때만 무선을 쓴다. heartbeat, polling, wake lock, 주기 타이머 없음.
- Galaxy 발견 신호(advertising)는 구독한 Mac이 없을 때만, `ADVERTISE_MODE_LOW_POWER`, `ADVERTISE_TX_POWER_LOW`(실측 후 조정)로 보낸다. 이 신호가 시작된 뒤 첫 30초는 `ADVERTISE_MODE_BALANCED` 신호를 함께 보내며, 종료는 Bluetooth 스택의 timeout에 맡긴다. 구독이 확보되면 둘 다 즉시 중단한다.
- 발견 신호에는 서비스 UUID만 넣는다. 기기 이름, 제조사 데이터, 알림 내용 없음.
- 외부 라이브러리 없음. JSON은 Android `org.json`, macOS `JSONSerialization`/`Codable`.

## GATT

| 항목 | UUID | 속성 | 권한(Galaxy GATT Server) |
|---|---|---|---|
| Service | `2065DDB6-FA24-45AF-BB0C-B9E1332A36A9` | primary | — |
| TX (Galaxy→Mac) | `11544672-5378-458A-90DC-28820E78CAA1` | Indicate | CCCD: `PERMISSION_READ_ENCRYPTED_MITM \| PERMISSION_WRITE_ENCRYPTED_MITM` |
| RX (Mac→Galaxy) | `9A21F2BB-EA39-45A9-BBAE-5DE3BF9E73BA` | Write (with response) | `PERMISSION_WRITE_ENCRYPTED_MITM` |

- 암호화 없이 구독/쓰기가 시도되면 거절되고 페어링이 시작되는지가 PoC 검증 항목이다. 동작하지 않으면 권한을 `*_ENCRYPTED`로 낮춘 결과도 기록한다.
- macOS는 페어링한 기기의 옛 handle을 계속 쓸 수 있다. Galaxy는 마지막 구독 때의 Mac과 서비스 handle을 저장해 두고, 같은 Mac이 연결됐는데 handle이 다르면 구독 전 첫 MTU 교환 시점에 연결당 한 번만 서비스를 다시 등록해 Service Changed를 보낸다.
- Galaxy는 `onNotificationSent` 콜백을 받은 뒤에만 다음 조각을 보낸다(연결당 동시 1개).

## 프레임 (모든 TX/RX 값 공통)

```
offset 0  u8   version   = 1
offset 1  u8   flags     = 0 (예약)
offset 2  u16  msgId     big-endian, 송신 측이 연결과 무관하게 1씩 증가(0xFFFF 다음 0)
offset 4  u16  index     big-endian, 0부터
offset 6  u16  count     big-endian, 이 메시지의 전체 조각 수(1 이상)
offset 8  ...  payload   메시지 UTF-8 바이트의 index번째 조각
```

- 값 최대 길이: Galaxy TX는 `min(MTU − 3, 512)`(MTU 통지 없으면 23 − 3 = 20), Mac RX는 `min(maximumWriteValueLength(for: .withoutResponse), 512)`(= ATT MTU − 3; `.withResponse` 값은 long write를 포함하므로 사용 금지). Galaxy RX는 prepare/execute write를 거절한다. 조각 payload 최대 = 값 최대 길이 − 8.
- 두 방향 모두 한 번에 메시지 하나만, index 0부터 순서대로 보낸다. 모든 조각의 payload는 비어 있지 않다.
- `flags`는 0, `count`는 1~4096, 누적 payload는 4096바이트 이하. 위반 시 그 메시지를 폐기한다.
- 수신 측은 미완성 메시지를 하나만 가진다. 새 index 0이 오면 이전 미완성을 버리고 대체한다. 기대한 다음 index가 아닌 조각(중복·순서 오류), 같은 메시지에서 msgId·count 변경, version 불일치는 그 메시지를 폐기한다.
- 재조립 만료: 마지막 정상 조각 수신 시각부터 5초(실측에서 3,500바이트 한 건에 약 3.4초가 걸려 첫 조각 기준에서 변경). 연결이 끊기면 미완성을 버린다.
- 재조립이 끝난 뒤에만 strict UTF-8 디코딩(잘못된 바이트는 폐기, 대체 문자 금지)과 JSON 파싱을 한다.
- RX의 ATT Write 응답은 "조각 수신 확인"일 뿐이다. Galaxy는 마지막 조각에서 구문·범위 오류가 있거나, 등록 상태에 맞지 않는 종류이거나, SEND 처리 중 새 SEND가 오면 GATT 오류 응답을 돌려준다.
- 등록하지 않은 기기의 구독은 `Insufficient Authorization`(0x08)으로 거절한다.
- HELLO는 보호된 CCCD 구독 성공 직후 1회 보내며, 앱 수준 인증의 증거가 아니다.

## 메시지 (재조립된 UTF-8 JSON)

공통 필드: `v`(=1), `t`(종류), `ts`(송신 시각, epoch ms).

| t | 방향 | 추가 필드 | 의미 |
|---|---|---|---|
| `DUMMY` | Galaxy→Mac | `seq`(int), `body`(string) | 더미 알림. `seq`는 앱 프로세스 시작 후 1부터 계속 증가한다. Mac은 수신 시각과 `ts` 차이(기기 간 시계 차 포함), seq 누락·중복을 기록한다. |
| `SEND` | Mac→Galaxy | `n`(int, 1~200), `size`(int, body 바이트 목표, 0~3500), `text`(`"ascii"`\|`"ko"`\|`"emoji"`) | PoC 자동 시험용. Galaxy가 DUMMY를 n개 연속 전송한다. body는 완전한 코드포인트(ascii 1B, 한글 3B, emoji 4B)를 반복해 `size` 이하 최대 길이로 만든다. |
| `NOTIFY` | Galaxy→Mac | `app`(string, 비어 있지 않음), `title`(string), `body`(string) | 사용자가 고른 앱의 새 알림. `ts`는 게시 시각이다. 전체가 4096바이트를 넘으면 `body` 끝을 자르고 `…`을 붙인다. 송신 기기 인증을 마칠 때까지 실제 알림은 앱 이름과 고정 문구만 보낸다. |
| `CONFIRM` | Mac→Galaxy | — | 사용자가 Mac에서 등록을 승인했다. 등록 확인 중에만 유효하다. |
| `HELLO` | Galaxy→Mac | `app`(string, 버전), `relink`(bool, 선택), `code`(숫자 6자리 string, 선택), `missed`(int, 1 이상, 선택) | 구독 직후 1회, 등록 확정 때 1회 더. `code`가 있으면 등록 확인 중이다. `missed`는 연결이 없거나 대기열(20건)이 차서 보내지 못한 알림 수이며, 그 알림은 보관하거나 다시 보내지 않는다. Mac은 이 메시지를 받아야 "연결됨"으로 표시한다. `relink`가 true면 Galaxy가 이 링크에서 서비스를 다시 등록한 것이므로, Mac은 연결을 끊고 바로 한 번 새로 맺는다. 다음 HELLO도 true면 재시도 간격을 늘린다(그 링크에서는 macOS가 다음 Service Changed를 버릴 수 있음). |

### 등록

서로 등록한 한 쌍만 연결한다. Galaxy는 Mac의 주소를, Mac은 CoreBluetooth의 기기 식별자를 저장한다.

1. 사용자가 양쪽에서 등록을 시작한다. 누른 때부터 2분 동안만 새 상대를 받으며 도중에 늘리지 않는다. 등록이 없고 등록 중도 아니면 Galaxy는 발견 신호를 보내지 않고 Mac은 찾지 않는다.
2. Galaxy는 구독한 Mac에 새로 만든 `code`를 HELLO로 보낸다(`relink`면 새 연결에서 보낸다). 양쪽이 숫자를 보여 주고 사용자가 비교한다.
3. Mac에서 승인하면 `CONFIRM`을 보낸다. Galaxy는 `CONFIRM`과 자기 쪽 승인을 모두 받고 그 Mac이 페어링된 상태일 때 `code` 없는 HELLO를 보내고, 그 Indication의 수신 확인이 오면 저장한다.
4. Mac은 직접 승인한 뒤 `code` 없는 HELLO를 받아야 저장하고 "연결됨"으로 표시한다. 도중에 끊기면 새 숫자로 다시 시작한다. 확정 순간에 한쪽만 저장된 경우: Mac만 저장했으면 다음 등록에서 `code`를 받고 스스로 지우며, Galaxy만 저장했으면 Mac이 Galaxy에서 기존 등록을 해제하라고 안내한다.

- 등록 해제는 각 기기에서 한다. 등록한 Galaxy가 0x08로 거절하거나 `code`를 보내면 Mac도 등록을 지운다. Mac과의 페어링이 지워지면 Galaxy도 등록을 지운다.
- 한계: Mac의 기기 식별자는 상대가 진짜 Galaxy라는 증명이 아니다. 실제 알림 본문을 보내기 전에 송신 기기 인증을 따로 정한다.

예시:
```json
{"v":1,"t":"DUMMY","ts":1797559200000,"seq":7,"body":"안녕하세요 🙂"}
```

- 정수 필드는 JSON 정수만 허용한다(Bool·실수 거절). `ts`는 0~253402300799999, `seq`는 1 이상. 필수 필드가 없거나 범위를 벗어난 메시지는 폐기하고 집계하지 않는다.
- 지연 통계(중앙값·p95)는 nearest-rank, 즉 정렬한 값의 `ceil(p/100 × n)`번째 실제 측정값이다. 보간하지 않는다.

## 테스트 벡터

| 이름 | 입력 | 기대 |
|---|---|---|
| 단일 조각 | MTU 185, body `"hi"` | count=1 |
| 최소 MTU | MTU 23(값 20, payload 12), body `"안녕하세요 🙂"` | 한글·이모지 바이트가 조각 경계에서 잘려도 재조립 후 원문 일치 |
| 상한 | 재조립 4096바이트 | 수락 |
| 상한 초과 | 4097바이트 | 송신 측이 보내지 않음, 수신 측이 폐기 |
| 잘못된 index | index=count | 해당 msgId 폐기, 연결 유지 |
| 조각 중 단절 | 3조각 중 2개 수신 후 연결 끊김 | 미완성 폐기, 재연결 후 새 메시지 정상 |
