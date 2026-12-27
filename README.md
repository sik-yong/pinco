# Pinco

Android 휴대폰에 온 문자·카카오톡 등의 알림을 Mac 메뉴 막대에 띄워 주는 앱입니다.

- 휴대폰과 Mac이 **Bluetooth(BLE)로만** 직접 통신합니다. 서버나 인터넷을 거치지 않습니다.
- 등록한 Mac 한 대만 알림을 받을 수 있습니다.
- Mac의 Pinco는 받은 메시지를 파일로 저장하지 않습니다. 다만 macOS 알림 센터 카드에는 본문이 들어가며, Pinco가 읽은 메시지는 5분, 안 읽은 메시지는 1시간 뒤에 카드와 함께 지웁니다.

필요한 것: macOS 14 이상 Mac, Android 14 이상 휴대폰 (Galaxy S26 Ultra에서 시험)

## Mac 앱 설치

터미널(응용 프로그램 → 유틸리티 → 터미널)에 아래 한 줄을 붙여 넣고 Enter를 누릅니다.

```sh
f=$(mktemp) && curl -fsSL https://raw.githubusercontent.com/sik-yong/pinco/main/install.sh -o "$f" && sh "$f"; rm -f "$f"
```

이 GitHub 저장소에서 HTTPS로 최신 Release를 받아 `~/Applications`에 설치하고 바로 실행합니다. 업데이트할 때도 같은 줄을 다시 실행하면 됩니다.

Pinco는 Apple 유료 개발자 인증과 공증(Apple의 악성 코드 검사)을 받지 않은 앱입니다. 이 저장소를 믿을 때만 설치하세요. macOS 설정에 따라 처음 실행할 때 승인을 요구할 수 있습니다. 그럴 때는 아래 "터미널 없이 설치하기"의 3~4번을 따르세요. 업데이트 뒤에는 Bluetooth 허용을 다시 물을 수 있습니다.

<details>
<summary>터미널 없이 설치하기</summary>

1. [Releases](https://github.com/sik-yong/pinco/releases/latest)에서 `Pinco-mac.zip`을 받아 압축을 풉니다.
2. `Pinco.app`을 응용 프로그램 폴더로 옮기고 실행합니다.
3. "Apple은 악성 코드가 없음을 확인할 수 없습니다"가 뜨면 **완료**를 누릅니다.
4. 시스템 설정 → 개인정보 보호 및 보안 → 아래쪽 **그래도 열기**를 누릅니다.

이 앱은 Apple 유료 개발자 인증을 받지 않아 처음 한 번 이 과정이 필요합니다.
</details>

처음 실행하면 Bluetooth 사용과 알림 허용을 묻습니다. 둘 다 허용해 주세요.

## Android 앱 설치

1. 휴대폰 브라우저로 [Releases](https://github.com/sik-yong/pinco/releases/latest)에서 `Pinco-android.apk`를 받아 엽니다.
2. "출처를 알 수 없는 앱" 설치를 묻으면 허용합니다.
3. Pinco를 열고 주변 기기(Bluetooth) 권한을 묻으면 허용합니다.

## 등록

1. Mac: 메뉴 막대의 Pinco 아이콘 → **Galaxy 등록…**
2. 휴대폰: Pinco → **Mac 등록**
3. 휴대폰과 Mac에 뜬 숫자가 같은지 확인하고 양쪽에서 **등록**을 누릅니다.
4. 연결되면 휴대폰 Pinco에 **알림** 항목이 나타납니다. **알림을 보낼 앱**에서 Mac으로 보낼 앱을 고릅니다.
5. **알림 접근 허용**이 나타나면 눌러서 Pinco를 켭니다.
   - 스위치가 회색으로 막혀 있으면: 설정 → 애플리케이션 → Pinco → 오른쪽 위 ⋮ → **제한된 설정 허용**을 누른 뒤 다시 시도합니다. 브라우저로 받은 앱에 Android가 거는 보호 장치입니다.
6. 인증번호 문자도 받으려면 **인증번호 보내기**를 누르고 Android 승인 창에서 Mac을 허용합니다.
   - Android 15부터 인증번호가 든 알림은 연결된 기기(Companion) 앱이 아니면 "민감한 알림 콘텐츠 숨김"으로 가려집니다. 이 승인으로 Pinco를 Mac의 연결된 기기 앱으로 등록합니다.

이후에는 두 기기가 가까이 있으면 자동으로 연결됩니다.

## 삭제

- Mac: Pinco 메뉴에서 **Galaxy 등록 해제…** 후 종료하고, `~/Applications/Pinco.app`을 휴지통으로 옮깁니다.
- Android: Pinco에서 **등록 해제** 후 앱을 삭제합니다.
- 양쪽 Bluetooth 설정에서 상대 기기도 지워 주세요.

## 개발자용

- Mac: `cd mac && swift test && ./build.sh --poc-stable-id --install`
- Android: `cd android && ./gradlew assembleDebug`
- 배포 파일: `./release.sh` → `dist/Pinco-mac.zip`, `dist/Pinco-android.apk`
  - 배포 전에 `mac/Info.plist`의 `CFBundleShortVersionString`과 `android/app/build.gradle.kts`의 `versionName`을 같은 값으로 올리고, `versionCode`도 1 올립니다.
  - Android 서명 키는 `~/.pinco/pinco-release.jks`(비밀번호는 키체인 `pinco-release-keystore`)에 있습니다. 키를 잃으면 업데이트가 안 되므로 따로 백업합니다.
- 통신 규약: [docs/PROTOCOL.md](docs/PROTOCOL.md)

## 라이선스

[MIT](LICENSE)
