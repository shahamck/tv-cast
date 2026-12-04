#!/usr/bin/env bash
# Builds dist/tv-cast.apk with the bare Android build tools (no Gradle, no Android Studio).
# Needs: JDK 17 and the Android SDK packages build-tools;34.0.0 + platforms;android-34.
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"
BT="$SDK/build-tools/37.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
VERSION_CODE="${VERSION_CODE:-$(date +%y%m%d%H)}"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$JAVA_HOME/bin/javac"; do
  [ -e "$f" ] || { echo "missing: $f  (see README › Toolchain)"; exit 1; }
done

[ -d libs/run ] && [ -n "$(ls libs/run 2>/dev/null)" ] || ./libs.sh
RUN_LIBS="$(ls libs/run/*.jar | tr '\n' ':')"
COMPILE_LIBS="$(ls libs/compile/*.jar | tr '\n' ':')"

rm -rf build && mkdir -p build/gen build/classes build/dex build/assets dist

echo "› resources"
"$BT/aapt2" compile --dir android/res -o build/res.zip
rsync -a --exclude '.DS_Store' web/ build/assets/web/
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" \
  --manifest android/AndroidManifest.xml -A build/assets --java build/gen \
  --min-sdk-version 26 --target-sdk-version 30 \
  --version-code "$VERSION_CODE" --version-name 1.0 \
  -0 mp4 -0 png build/res.zip

echo "› java"
javac -nowarn -Xlint:-options --release 8 -encoding UTF-8 -classpath "$PLATFORM:$RUN_LIBS$COMPILE_LIBS" -d build/classes \
  $(find core/src android/src build/gen -name '*.java')

echo "› dex"
# Our classes plus ExoPlayer & co. More than 64K methods, so d8 writes classes.dex, classes2.dex, …
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" $(for j in libs/compile/*.jar; do echo --classpath "$j"; done) \
  --output build/dex $(find build/classes -name '*.class') libs/run/*.jar 2> >(grep -v "^Warning" >&2)

echo "› package"
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes*.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

# A local signing key, made once. Keep it: Android only installs updates signed with the same key.
KS=keystore/tv-cast.jks
if [ ! -f "$KS" ]; then
  mkdir -p keystore
  keytool -genkeypair -keystore "$KS" -storepass tvcast-local -keypass tvcast-local -alias tvcast \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TV Cast, O=B1T Studios" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:tvcast-local --ks-key-alias tvcast --out dist/tv-cast.apk build/aligned.apk
"$BT/apksigner" verify dist/tv-cast.apk
ls -lh dist/tv-cast.apk | awk '{print "✓ " $9 "  " $5}'
