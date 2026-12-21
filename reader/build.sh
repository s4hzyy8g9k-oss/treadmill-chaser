#!/usr/bin/env bash
# Manual APK build (aapt2 -> javac -> d8 -> zipalign -> apksigner). No Gradle.
set -euo pipefail
# Point these at your JDK 21 and Android SDK (or export JAVA_HOME / ANDROID_SDK).
JDK="${JAVA_HOME:?set JAVA_HOME to your JDK 21 install}"
SDK="${ANDROID_SDK:?set ANDROID_SDK to your Android SDK install}"
BT="$SDK/build-tools/35.0.0"
PLAT="$SDK/platforms/android-34/android.jar"
export JAVA_HOME="$JDK"; export PATH="$JDK/bin:$PATH"
cd "$(dirname "$0")"

rm -rf build && mkdir -p build/classes build/dex build/gen

echo "[1/6] aapt2 link (manifest -> base.apk)"
"$BT/aapt2" link -o build/base.apk -I "$PLAT" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 24 --target-sdk-version 34 \
  --java build/gen

echo "[2/6] javac"
# -XDstringConcat=inline: force StringBuilder concat instead of invokedynamic
# StringConcatFactory (JDK9+ default), which this d8 build cannot desugar.
"$JDK/bin/javac" -source 8 -target 8 -Xlint:-options -g \
  -XDstringConcat=inline \
  -classpath "$PLAT" -d build/classes \
  src/com/homelab/fitproread/MainActivity.java

echo "[3/6] d8 (dex)"
find build/classes -name '*.class' > build/classlist.txt
"$BT/d8" --release --min-api 24 --lib "$PLAT" --output build/dex @build/classlist.txt

echo "[4/6] add classes.dex to apk"
( cd build/dex && "$JDK/bin/jar" uf ../base.apk classes.dex )

echo "[5/6] zipalign"
"$BT/zipalign" -f -p 4 build/base.apk build/aligned.apk

echo "[6/6] sign"
# Keystore lives OUTSIDE build/ (which is wiped each run) so the signing key is
# stable across builds -> no INSTALL_FAILED_UPDATE_INCOMPATIBLE on reinstall.
KS=debug.ks
if [ ! -f "$KS" ]; then
  "$JDK/bin/keytool" -genkeypair -keystore "$KS" \
    -storepass android -keypass android -alias debug \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Homelab Debug" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android \
  --key-pass pass:android --min-sdk-version 24 \
  --out build/fitproread.apk build/aligned.apk
"$BT/apksigner" verify --min-sdk-version 24 build/fitproread.apk >/dev/null && echo "verified OK"
ls -la build/fitproread.apk
