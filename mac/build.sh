#!/bin/sh
# Pinco.app 빌드: SwiftPM 컴파일 → 앱 번들 구성 → 로컬 전용 ad-hoc 서명
set -eu
cd "$(dirname "$0")"
swift build -c release --product Pinco
APP=build/Pinco.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp .build/release/Pinco "$APP/Contents/MacOS/"
cp Info.plist "$APP/Contents/"
mkdir -p "$APP/Contents/Resources"
cp Resources/* "$APP/Contents/Resources/"  # 앱 아이콘, 메뉴바 아이콘(원본: design/icon/v4a)
if [ "${1:-}" = "--poc-stable-id" ]; then
  # PoC 전용: ad-hoc 기본 요구사항(cdhash)은 빌드마다 바뀌어 Bluetooth 권한을 매번 다시 묻는다.
  # 번들 ID로 고정하면 유지되지만, 같은 ID의 다른 로컬 앱도 통과한다. 실사용은 개발 인증서로 서명한다.
  codesign --force --sign - -r='designated => identifier "dev.pinco.mac"' "$APP"
else
  codesign --force --sign - "$APP"
fi
echo "$APP"
