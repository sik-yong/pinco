#!/bin/sh
# 배포 파일 만들기: dist/Pinco-mac.zip, dist/Pinco-android.apk
# 서명 키: ~/.pinco/pinco-release.jks (저장소 밖), 비밀번호: 키체인 항목 pinco-release-keystore
# 키를 잃으면 이미 설치한 사람은 앱을 지우고 새로 설치해야 하므로 ~/.pinco를 따로 백업한다.
set -eu
cd "$(dirname "$0")"
KS="$HOME/.pinco/pinco-release.jks"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$ANDROID_HOME/build-tools/$(ls "$ANDROID_HOME/build-tools" | sort -V | tail -1)"

[ -f "$KS" ] || { echo "서명 키 없음: $KS" >&2; exit 1; }
security find-generic-password -a pinco -s pinco-release-keystore >/dev/null || { echo "키체인에 서명 키 비밀번호 없음" >&2; exit 1; }

# 두 앱 버전이 같아야 한 Release로 묶는다
MAC_V=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' mac/Info.plist)
AND_V=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' android/app/build.gradle.kts)
[ "$MAC_V" = "$AND_V" ] || { echo "버전 불일치: mac $MAC_V, android $AND_V" >&2; exit 1; }

rm -rf dist && mkdir dist

(cd mac && swift test && ./build.sh --universal >/dev/null)
ditto -c -k --keepParent mac/build/Pinco.app dist/Pinco-mac.zip
rm -rf mac/build/Pinco.app

(cd android && ./gradlew -q assembleRelease lintRelease)
# 비밀번호는 apksigner에만 넘긴다(테스트·Gradle 프로세스에 남지 않게)
PINCO_KS_PASS=$(security find-generic-password -a pinco -s pinco-release-keystore -w) \
"$BT/apksigner" sign --ks "$KS" --ks-pass env:PINCO_KS_PASS \
  --out dist/Pinco-android.apk android/app/build/outputs/apk/release/app-release-unsigned.apk
"$BT/apksigner" verify dist/Pinco-android.apk
rm -f dist/Pinco-android.apk.idsig

echo "v$MAC_V"
ls -l dist
