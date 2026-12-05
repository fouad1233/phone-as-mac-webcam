#!/bin/sh
# Builds PhoneCam.apk with only the Android build-tools: no Gradle, no Android Studio.
# Needs: build-tools;34.0.0 + platforms;android-34 (≈490 MB) and any JDK ≥ 11.
set -e
cd "$(dirname "$0")"
SDK=/opt/homebrew/share/android-commandlinetools
[ -d "$ANDROID_HOME/build-tools/34.0.0" ] && SDK=$ANDROID_HOME
BT=$SDK/build-tools/34.0.0
JAR=$SDK/platforms/android-34/android.jar
[ -n "$JAVA_HOME" ] || JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null || true)
export JAVA_HOME
VERSION=${VERSION:-1.0}

rm -rf build && mkdir -p build/classes build/gen build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o build/base.apk build/res.zip \
  --java build/gen --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 1 --version-name "$VERSION"
javac -nowarn -Xlint:-options --release 11 -classpath "$JAR" -d build/classes $(find src build/gen -name '*.java')
"$BT/d8" --release --min-api 30 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --out build/PhoneCam.apk build/aligned.apk
ls -lh build/PhoneCam.apk | awk '{print "built", $9, $5}'
