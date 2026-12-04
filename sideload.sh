#!/usr/bin/env bash
# Installs dist/tv-cast.apk on the TV over the network with adb.
#
#   ./sideload.sh                      # TV at 192.168.0.111, port 5555 (Mi TV "USB debugging")
#   ./sideload.sh 192.168.0.111:37215  # a "Wireless debugging" port
#   ./sideload.sh pair 192.168.0.111:41234 123456   # one-time pairing for Wireless debugging
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"
ADB="$(command -v adb || echo "$SDK/platform-tools/adb")"
[ -x "$ADB" ] || { echo "adb not found (sdkmanager \"platform-tools\")"; exit 1; }
PKG=com.b1t.tvcast

if [ "${1:-}" = "pair" ]; then
  "$ADB" pair "$2" "$3"
  echo "Paired. Now run: ./sideload.sh <ip>:<connect port shown under Wireless debugging>"
  exit 0
fi

TARGET="${1:-192.168.0.111}"
[[ "$TARGET" == *:* ]] || TARGET="$TARGET:5555"
[ -f dist/tv-cast.apk ] || ./build.sh

echo "› connecting to $TARGET (accept the 'Allow debugging?' prompt on the TV the first time)"
"$ADB" connect "$TARGET" >/dev/null || true
for i in $(seq 1 30); do
  state="$("$ADB" -s "$TARGET" get-state 2>/dev/null || true)"
  [ "$state" = "device" ] && break
  [ $i = 1 ] && echo "  waiting for the TV… ($("$ADB" devices | grep "$TARGET" || echo 'not connected'))"
  sleep 2
  "$ADB" connect "$TARGET" >/dev/null 2>&1 || true
done
[ "$("$ADB" -s "$TARGET" get-state 2>/dev/null)" = "device" ] || { echo "✗ TV didn't accept adb. Is debugging on and the prompt accepted?"; exit 1; }

echo "› installing"
"$ADB" -s "$TARGET" install -r -g dist/tv-cast.apk
# Allow coming to the front when a phone casts while another app is open.
"$ADB" -s "$TARGET" shell appops set $PKG SYSTEM_ALERT_WINDOW allow || true
"$ADB" -s "$TARGET" shell am start -n $PKG/.MainActivity >/dev/null
echo "✓ TV Cast is installed and open on the TV."
