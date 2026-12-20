#!/usr/bin/env bash
# Builds RelayRoute without Gradle using the Android SDK tools installed in this workspace.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-arm64}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
KEYTOOL="$JAVA_HOME/bin/keytool"
ANDROID_JAR="${ANDROID_JAR:-/root/android/plat/android-13/android.jar}"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-/root/android/bt/android-14}"
TERMUX_PREFIX="${TERMUX_PREFIX:-/root/android/termux/ext/data/data/com.termux/files/usr}"
D8_JAR="$BUILD_TOOLS/lib/d8.jar"
APKSIGNER_JAR="$BUILD_TOOLS/lib/apksigner.jar"
BUILD_DIR="build"
SIGN_DIR=".signing"
KEYSTORE="$SIGN_DIR/relayroute.keystore"
STORE_PASS="relayroute"

# Fail before removing previous build outputs if the real engines are missing.
python3 tools/package_magpie_runtime.py runtime/android --check

run_aapt2() {
  if [ -x "$TERMUX_PREFIX/bin/aapt2" ]; then
    (export LD_LIBRARY_PATH="$TERMUX_PREFIX/lib"; "$TERMUX_PREFIX/bin/aapt2" "$@")
  else
    "$BUILD_TOOLS/aapt2" "$@"
  fi
}

run_zipalign() {
  if [ -x "$TERMUX_PREFIX/bin/zipalign" ]; then
    (export LD_LIBRARY_PATH="$TERMUX_PREFIX/lib"; "$TERMUX_PREFIX/bin/zipalign" "$@")
  else
    "$BUILD_TOOLS/zipalign" "$@"
  fi
}

mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/assets/www" "$SIGN_DIR"
rm -rf "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/assets" "$BUILD_DIR/base.apk" "$BUILD_DIR/res.zip" "$BUILD_DIR/aligned.apk" "$BUILD_DIR/RelayRoute.apk"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/assets/www"
cp -r www/. "$BUILD_DIR/assets/www/"
python3 tools/package_magpie_runtime.py runtime/android --stage "$BUILD_DIR/assets/magpie"

echo "[1/6] resources"
run_aapt2 compile --dir res -o "$BUILD_DIR/res.zip"
run_aapt2 link -o "$BUILD_DIR/base.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java "$BUILD_DIR/gen" \
  --min-sdk-version 26 --target-sdk-version 33 \
  -A "$BUILD_DIR/assets" \
  "$BUILD_DIR/res.zip"

echo "[2/6] java"
find src "$BUILD_DIR/gen" -name '*.java' > "$BUILD_DIR/sources.txt"
"$JAVAC" --release 8 -encoding UTF-8 -classpath "$ANDROID_JAR" -d "$BUILD_DIR/classes" @"$BUILD_DIR/sources.txt"
python3 tools/strip_method_parameters.py "$BUILD_DIR/classes"

echo "[3/6] dex"
find "$BUILD_DIR/classes" -name '*.class' > "$BUILD_DIR/classes.txt"
"$JAVA" -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$BUILD_DIR/dex" @"$BUILD_DIR/classes.txt"

echo "[4/6] package"
cp "$BUILD_DIR/base.apk" "$BUILD_DIR/unsigned.apk"
python3 - "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
PY
python3 tools/package_magpie_runtime.py runtime/android --apk "$BUILD_DIR/unsigned.apk"
run_zipalign -f 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

echo "[5/6] sign"
if [ ! -f "$KEYSTORE" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -alias relayroute -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$STORE_PASS" -keypass "$STORE_PASS" \
    -dname "CN=RelayRoute, OU=Local, O=RelayRoute, L=Local, S=Local, C=CN" >/dev/null 2>&1
  chmod 600 "$KEYSTORE"
fi
"$JAVA" -jar "$APKSIGNER_JAR" sign --ks "$KEYSTORE" --ks-key-alias relayroute \
  --ks-pass "pass:$STORE_PASS" --key-pass "pass:$STORE_PASS" \
  --out "$BUILD_DIR/RelayRoute.apk" "$BUILD_DIR/aligned.apk"
"$JAVA" -jar "$APKSIGNER_JAR" verify "$BUILD_DIR/RelayRoute.apk" >/dev/null
echo "      signing certificate:"
"$JAVA" -jar "$APKSIGNER_JAR" verify --print-certs "$BUILD_DIR/RelayRoute.apk" | head -3

echo "[6/6] deliver"
mkdir -p /sdcard/Download/DSH-Go 2>/dev/null || true
if [ -d /sdcard/Download/DSH-Go ]; then
  cp "$BUILD_DIR/RelayRoute.apk" /sdcard/Download/DSH-Go/RelayRoute.apk
  echo "      copied to /sdcard/Download/DSH-Go/RelayRoute.apk"
fi
ls -lh "$BUILD_DIR/RelayRoute.apk"
