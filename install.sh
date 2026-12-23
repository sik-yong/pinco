#!/bin/sh
# Pinco Mac 앱 설치/업데이트: 최신 Release를 받아 ~/Applications에 넣고 실행한다.
# 사용법은 README 참고. 스크립트 전체를 받은 뒤 실행한다(중간에 끊긴 스크립트가 실행되지 않게).
set -eu

main() {
  URL="${PINCO_URL:-https://github.com/sik-yong/pinco/releases/latest/download/Pinco-mac.zip}"
  DEST="$HOME/Applications/Pinco.app"
  TMP=$(mktemp -d)
  trap 'rm -rf "$TMP"' EXIT

  echo "Pinco 내려받는 중..."
  curl -fsSL "$URL" -o "$TMP/Pinco.zip"
  ditto -x -k "$TMP/Pinco.zip" "$TMP"
  [ -d "$TMP/Pinco.app" ] || { echo "내려받은 파일에 Pinco.app이 없습니다" >&2; exit 1; }
  # 내려받는 중 깨진 파일이면 여기서 멈춘다(게시자 확인은 아님: HTTPS로 받은 GitHub 주소를 믿는다)
  codesign --verify --strict "$TMP/Pinco.app"

  mkdir -p "$HOME/Applications"
  # 지난 교체가 중간에 끊겼으면 남은 앱부터 되돌린다
  if [ ! -e "$DEST" ] && [ -e "$DEST.old" ]; then mv "$DEST.old" "$DEST"; fi
  rm -rf "$DEST.new" "$DEST.old"
  ditto "$TMP/Pinco.app" "$DEST.new"  # 같은 폴더에 먼저 준비해 교체는 이름만 바꾼다
  pkill -x Pinco && sleep 2 || true
  if [ -e "$DEST" ]; then mv "$DEST" "$DEST.old"; fi
  if ! mv "$DEST.new" "$DEST"; then
    if [ -e "$DEST.old" ]; then mv "$DEST.old" "$DEST"; open "$DEST" || true; fi
    echo "설치 실패: 이전 앱을 되돌림" >&2; exit 1
  fi
  # 새 앱이 바로 실행되지 않으면 이전 앱으로 되돌린다. 백업은 실행 성공 뒤에 지운다.
  if ! open "$DEST"; then
    if [ -e "$DEST.old" ]; then rm -rf "$DEST"; mv "$DEST.old" "$DEST"; open "$DEST" || true; fi
    echo "설치 실패: 새 앱을 실행하지 못해 이전 앱을 되돌림" >&2; exit 1
  fi
  rm -rf "$DEST.old"
  echo "설치 완료: $DEST (메뉴 막대에서 Pinco 아이콘을 찾으세요)"
}

main "$@"
