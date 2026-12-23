#!/bin/sh
# Pinco.app 빌드: SwiftPM 컴파일 → 앱 번들 구성 → 로컬 전용 ad-hoc 서명
set -eu
cd "$(dirname "$0")"
STABLE= INSTALL= ARCHS=
for arg in "$@"; do
  case "$arg" in
    --poc-stable-id) STABLE=1;;
    --universal) ARCHS="--arch arm64 --arch x86_64";;  # 배포용: Intel Mac도 실행
    --install) INSTALL=1;;
    *) echo "알 수 없는 옵션: $arg" >&2; exit 2;;
  esac
done
# shellcheck disable=SC2086
swift build -c release --product Pinco $ARCHS
BIN=$(swift build -c release --product Pinco $ARCHS --show-bin-path)
APP=build/Pinco.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp "$BIN/Pinco" "$APP/Contents/MacOS/"
cp Info.plist "$APP/Contents/"
mkdir -p "$APP/Contents/Resources"
cp Resources/* "$APP/Contents/Resources/"  # 앱 아이콘, 메뉴바 아이콘(원본: design/icon/v4a)
if [ -n "$STABLE" ]; then
  # PoC 전용: ad-hoc 기본 요구사항(cdhash)은 빌드마다 바뀌어 Bluetooth 권한을 매번 다시 묻는다.
  # 번들 ID로 고정하면 유지되지만, 같은 ID의 다른 로컬 앱도 통과한다. 실사용은 개발 인증서로 서명한다.
  codesign --force --sign - -r='designated => identifier "dev.pinco.mac"' "$APP"
else
  codesign --force --sign - "$APP"
fi
# --install: 개발 폴더에서 실행하면 macOS가 알림에 앱 아이콘 대신 흰 네모를 보인다(macOS 27에서 확인).
# ~/Applications로 옮기고, 같은 ID의 앱이 둘로 등록되지 않게 빌드본 등록은 지운다.
if [ -n "$INSTALL" ]; then
  DEST="$HOME/Applications/Pinco.app"
  mkdir -p "$HOME/Applications"
  # 지난 교체가 중간에 끊겼으면 남은 앱부터 되돌린다. 실패하면 set -e로 멈춰 .old를 남긴다.
  if [ ! -e "$DEST" ] && [ -e "$DEST.old" ]; then mv "$DEST.old" "$DEST"; fi
  rm -rf "$DEST.new" "$DEST.old"
  cp -R "$APP" "$DEST.new"  # 같은 폴더에 먼저 준비해 교체는 이름만 바꾼다
  pkill -x Pinco && sleep 2 || true
  if [ -e "$DEST" ]; then mv "$DEST" "$DEST.old"; fi
  if ! mv "$DEST.new" "$DEST"; then
    if [ -e "$DEST.old" ]; then mv "$DEST.old" "$DEST"; open "$DEST"; fi
    echo "설치 실패: 이전 앱을 되돌림" >&2; exit 1
  fi
  rm -rf "$DEST.old"
  /System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister -u "$PWD/$APP" || true
  rm -rf "$APP"
  APP="$DEST"
  open "$APP"
fi
echo "$APP"
