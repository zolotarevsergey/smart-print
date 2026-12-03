#!/usr/bin/env bash
# Викладає випуск на сервер Oracle, поряд з Inertia: APK як smart-print-<версія>.apk і як smart-print.apk
# (стале посилання для завантаження), і перевіряє, що він роздається. Версія читається з APK.
#
# Останнім пишеться version.json: за ним встановлені застосунки бачать нову версію й оновлюються самі.
#
#   (cd android && ./gradlew assembleRelease) && tools/release-oracle.sh "Що нового в цій версії"
#
# Потрібні ssh-псевдонім wms-oracle (~/.ssh/config) і aapt2 (Android SDK build-tools).
set -euo pipefail

NOTES=${1:-}
APK=${2:-android/app/build/outputs/apk/release/app-release.apk}
HOST=wms-oracle
DIR=/opt/inertia-dist/smartprint   # тека Inertia, яку вже роздає Caddy: окремий конфіг не потрібен
URL=https://92-5-101-235.sslip.io/smartprint/

AAPT2=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/aapt2 | tail -1)
BADGING=$("$AAPT2" dump badging "$APK" | sed -n 1p)
grep -q "name='uk.mwms1488.print'" <<<"$BADGING" || { echo "Не релізна збірка Smart print: $APK" >&2; exit 1; }
CODE=$(sed -E "s/.*versionCode='([0-9]+)'.*/\1/" <<<"$BADGING")
NAME=$(sed -E "s/.*versionName='([^']+)'.*/\1/" <<<"$BADGING")
echo "Випуск $NAME ($CODE)"

ssh "$HOST" "mkdir -p $DIR"
scp -q "$APK" "$HOST:$DIR/smart-print-$NAME.apk.tmp"
ssh "$HOST" "cd $DIR && mv smart-print-$NAME.apk.tmp smart-print-$NAME.apk && cp smart-print-$NAME.apk smart-print.apk.tmp && mv smart-print.apk.tmp smart-print.apk"

python3 -c 'import json, sys
print(json.dumps({"versionCode": int(sys.argv[1]), "versionName": sys.argv[2], "url": sys.argv[3], "notes": sys.argv[4]},
                 ensure_ascii=False, indent=2))' "$CODE" "$NAME" "${URL}smart-print-$NAME.apk" "$NOTES" \
  | ssh "$HOST" "cat > $DIR/version.json.tmp && mv $DIR/version.json.tmp $DIR/version.json"

curl -fsS "${URL}version.json" | grep "\"versionCode\": $CODE" >/dev/null && echo "version.json: $CODE"
[ "$(curl -sI -o /dev/null -w '%{http_code}' "${URL}smart-print.apk")" = 200 ] && echo "Роздається: ${URL}smart-print.apk"
