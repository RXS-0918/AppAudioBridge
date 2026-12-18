#!/usr/bin/env bash
set -euo pipefail

# ===== 可通过环境变量覆盖的路径与签名配置 =====
PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP="$PROJECT_DIR/app"
OUT="$PROJECT_DIR/out"
JDK="${JDK:-$HOME/jdk-17.0.11+9}"
SDK="${ANDROID_SDK:-$HOME/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"

# 签名：仓库不包含任何 keystore。
# 本地默认在 signing/release.jks 自动生成一个测试密钥；正式发布请用你自己的密钥并通过环境变量传入密码。
KS="${KEYSTORE_PATH:-$PROJECT_DIR/signing/release.jks}"
KEY_ALIAS="${KEY_ALIAS:-bridge}"
KEYSTORE_PASSWORD="${KEYSTORE_PASSWORD:-bridgepass}"
KEY_PASSWORD="${KEY_PASSWORD:-$KEYSTORE_PASSWORD}"

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$BT:$PATH"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

# ===== 依赖：首次构建自动从 Maven / Google Maven 下载，仓库不存放二进制 jar =====
echo "[0/7] dependencies"
mkdir -p "$APP/libs"
if [ ! -f "$APP/libs/shizuku-api.jar" ]; then
  TMP_DEP="$(mktemp -d)"
  for spec in "api:shizuku-api.jar" "provider:shizuku-provider.jar" "aidl:shizuku-aidl.jar" "shared:shizuku-shared.jar"; do
    ART="${spec%%:*}"; DEST="${spec##*:}"
    curl -fsSL "https://repo1.maven.org/maven2/dev/rikka/shizuku/${ART}/13.1.5/${ART}-13.1.5.aar" -o "$TMP_DEP/${ART}.aar"
    unzip -p "$TMP_DEP/${ART}.aar" classes.jar > "$APP/libs/${DEST}"
  done
  curl -fsSL "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.6.0/annotation-1.6.0.jar" \
    -o "$APP/libs/androidx-annotation.jar"
  rm -rf "$TMP_DEP"
fi

echo "[1/7] compile resources"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"

echo "[2/7] link resources"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 34 \
  "$OUT/res.zip"

echo "[3/7] compile java"
find "$APP/src" "$OUT/gen" -name '*.java' > "$OUT/sources.list"
"$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -Xlint:-options -Xlint:none \
  -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR:$APP/libs/*" \
  -d "$OUT/classes" @"$OUT/sources.list"

echo "[4/7] dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.list"
LIBS=$(find "$APP/libs" -name '*.jar' | sort | tr '\n' ' ')
"$BT/d8" --release --lib "$ANDROID_JAR" --min-api 29 \
  --output "$OUT/dex" $(cat "$OUT/classes.list") $LIBS

echo "[5/7] package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -u "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/7] keystore"
mkdir -p "$(dirname "$KS")"
if [ ! -f "$KS" ]; then
  "$JDK/bin/keytool" -genkeypair -v \
    -keystore "$KS" -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KEYSTORE_PASSWORD" -keypass "$KEY_PASSWORD" \
    -dname "CN=AppAudioBridge, O=Personal, C=CN" >/dev/null 2>&1
fi

echo "[7/7] sign"
"$BT/apksigner" sign \
  --ks "$KS" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEYSTORE_PASSWORD" --key-pass "pass:$KEY_PASSWORD" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$PROJECT_DIR/应用声转麦克风.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$PROJECT_DIR/应用声转麦克风.apk" | head -5
ls -lh "$PROJECT_DIR/应用声转麦克风.apk"
