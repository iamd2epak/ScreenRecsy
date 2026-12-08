#!/usr/bin/env bash
# Build a signed ScreenRecsy APK without Gradle (aapt2 + javac + dx/d8 + apksigner).
#
# Environment (optional):
#   ANDROID_HOME     Android SDK root (default: ~/Android/Sdk)
#   ANDROID_JAR      android.jar used to compile Java   (default: platforms/android-36)
#   ANDROID_RES_JAR  android.jar used to link resources (default: same as ANDROID_JAR)
#   BUILD_TOOLS      build-tools directory              (default: newest installed)
set -euo pipefail
cd "$(dirname "$0")"

VERSION_CODE=2
VERSION_NAME=1.1.0
MIN_SDK=29
TARGET_SDK=33

SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
JAR=${ANDROID_JAR:-$SDK/platforms/android-36/android.jar}
RESJAR=${ANDROID_RES_JAR:-$JAR}
BT=${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}
AAPT2=$(command -v "$BT/aapt2" || command -v aapt2)
ZIPALIGN=$(command -v "$BT/zipalign" || command -v zipalign)
APKSIGNER=$(command -v "$BT/apksigner" || command -v apksigner)

# Signing config: keystore.properties (never committed). A local key is created on first build.
if [ ! -f keystore.properties ]; then
  printf 'storeFile=release.keystore\nstorePassword=change-me\nkeyAlias=screenrecsy\nkeyPassword=change-me\n' > keystore.properties
  echo "Created keystore.properties — change the passwords before a public release."
fi
. ./keystore.properties
[ -f "$storeFile" ] || keytool -genkeypair -keystore "$storeFile" -alias "$keyAlias" -keyalg RSA -keysize 2048 \
  -validity 10000 -storepass "$storePassword" -keypass "$keyPassword" -dname "CN=ScreenRecsy" >/dev/null

rm -rf build && mkdir -p build/gen build/classes build/dex

"$AAPT2" compile --dir res -o build/res.zip
"$AAPT2" link -o build/base.apk -I "$RESJAR" --manifest AndroidManifest.xml \
  --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK \
  --version-code $VERSION_CODE --version-name $VERSION_NAME \
  --java build/gen build/res.zip

javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath "$JAR" -classpath "$JAR" \
  -d build/classes $(find build/gen src -name '*.java')

if [ -x "$BT/d8" ]; then
  "$BT/d8" --release --min-api $MIN_SDK --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
else
  "$BT/dx" --dex --min-sdk-version=26 --output=build/dex/classes.dex build/classes
fi

cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q -j ../unsigned.apk classes.dex)
"$ZIPALIGN" -f -p 4 build/unsigned.apk build/aligned.apk
"$APKSIGNER" sign --ks "$storeFile" --ks-key-alias "$keyAlias" \
  --ks-pass pass:"$storePassword" --key-pass pass:"$keyPassword" \
  --min-sdk-version $MIN_SDK --out build/ScreenRecsy.apk build/aligned.apk
"$APKSIGNER" verify build/ScreenRecsy.apk
echo "Built build/ScreenRecsy.apk ($VERSION_NAME)"
