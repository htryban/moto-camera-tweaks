#!/bin/sh
# Builds the LSPosed module APK. No Gradle: JDK 17+, aapt2, d8, zipalign, apksigner.
set -eu
cd "$(dirname "$0")"
ANDROID_JAR=${ANDROID_JAR:-/opt/android-sdk/android-36/android.jar}
AAPT_JAR=${AAPT_JAR:-/opt/android-sdk/android-11/android.jar}
D8_JAR=${D8_JAR:-/opt/android-sdk/android-16/lib/d8.jar}
KEYSTORE=${KEYSTORE:-$HOME/.android/freeformunlock.jks}
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex"
javac -nowarn --release 17 -cp "$ANDROID_JAR" -d "$OUT/stubs" $(find app/stubs app/libxposed-api -name '*.java')
javac -Xlint:-options --release 17 -cp "$ANDROID_JAR:$OUT/stubs" -d "$OUT/classes" $(find app/src -name '*.java')
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 34 --lib "$ANDROID_JAR" --classpath "$OUT/stubs" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
aapt2 compile --dir app/res -o "$OUT/app-res.zip"
aapt2 link -I "$AAPT_JAR" --manifest app/AndroidManifest.xml -o "$OUT/app.apk" "$OUT/app-res.zip"
(cd "$OUT/dex" && zip -q ../app.apk classes.dex)
(cd app/meta && zip -qr ../../"$OUT"/app.apk META-INF)
zipalign -f -p 4 "$OUT/app.apk" "$OUT/aligned.apk"
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias key --v4-signing-enabled false \
    --out "$OUT/CameraTweaks.apk" "$OUT/aligned.apk"
echo "Built $OUT/CameraTweaks.apk"
