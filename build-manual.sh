#!/bin/bash
# Manual APK build for RokuRemote using the standard Android SDK build-tools
# directly (aapt2 -> javac -> d8 -> zipalign -> apksigner).
#
# Why not Gradle? On Muse's VM the sandbox egress proxy breaks Java HTTP
# clients (HttpURLConnection and Gradle's Apache HttpClient both fail their
# CONNECT tunneling here; curl works). The app has zero library dependencies,
# so the build-tools pipeline below — the same tools AGP drives — needs no
# dependency downloads at all. See ~/android-build/BUILD-NOTES.md.
set -euo pipefail

SDK="$HOME/android-build/sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
export JAVA_HOME="$HOME/android-build/jdk"
export PATH="$JAVA_HOME/bin:$BT:$PATH"

PROJ="$(cd "$(dirname "$0")" && pwd)"
OUT="$PROJ/manual-build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile (resources: launcher icon mipmaps) =="
aapt2 compile \
    --dir "$PROJ/app/src/main/res" \
    -o "$OUT/compiled-res.zip"

echo "== aapt2 link (manifest + resources + package skeleton) =="
aapt2 link \
    -o "$OUT/app-unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
    --min-sdk-version 26 \
    --target-sdk-version 34 \
    --version-code 6 \
    --version-name 1.5 \
    "$OUT/compiled-res.zip"

echo "== javac =="
find "$PROJ/app/src/main/java" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 17 -target 17 \
    -cp "$ANDROID_JAR" \
    -d "$OUT/classes" \
    @"$OUT/sources.txt"

echo "== d8 (dex) =="
d8 --lib "$ANDROID_JAR" --min-api 26 \
    --output "$OUT/dex" \
    $(find "$OUT/classes" -name '*.class')

echo "== add classes.dex to APK =="
python3 - "$OUT/app-unsigned.apk" "$OUT/dex/classes.dex" <<'EOF'
import sys, zipfile, shutil
apk, dex = sys.argv[1], sys.argv[2]
shutil.copy(apk, apk + ".withdex")
with zipfile.ZipFile(apk + ".withdex", "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
shutil.move(apk + ".withdex", apk)
print("classes.dex added")
EOF

echo "== zipalign =="
zipalign -f -p 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"

echo "== keystore (standard Android debug identity) =="
KS="$PROJ/debug.keystore"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -v \
        -keystore "$KS" -alias androiddebugkey \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -storepass android -keypass android \
        -dname "CN=Android Debug,O=Android,C=US"
fi

echo "== apksigner sign =="
apksigner sign \
    --ks "$KS" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android \
    --out "$OUT/RokuRemote.apk" \
    "$OUT/app-aligned.apk"

echo "== verify =="
apksigner verify --print-certs "$OUT/RokuRemote.apk" | head -4
aapt2 dump badging "$OUT/RokuRemote.apk" | head -4
ls -la "$OUT/RokuRemote.apk"
echo "BUILD OK: $OUT/RokuRemote.apk"
