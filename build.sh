#!/bin/bash
# 手工构建链：aapt2 + javac + d8 + zipalign + apksigner
# 前置：Temurin JDK 17 与 Android SDK（platform 34 / build-tools 34.0.0）
# 请设置 JAVA_HOME（JDK 17）与 ANDROID_HOME（Android SDK）。
# Xposed API 82 jar 在 libs/xposed-api-82.jar，仅 compileOnly；
# 仓库不含二进制 jar，缺失时脚本自动从 api.xposed.info 下载
# de.robv.android.xposed:api:82。
set -e
export LANG=C.UTF-8
export LC_ALL=C.UTF-8
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-}"
[ -n "$JAVA_HOME" ] && export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
export JAVA_TOOL_OPTIONS="-Xmx512m"

BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
XPOSED_JAR="libs/xposed-api-82.jar"
OUT_APK="build/douyin-fav-v1.1.apk"
KS_PASS="${KEYSTORE_PASSWORD:-}"
if [ -z "$KS_PASS" ]; then echo "请先设置环境变量 KEYSTORE_PASSWORD（你自己的 keystore 密码）" >&2; exit 1; fi

if [ ! -f "$XPOSED_JAR" ]; then
    echo "== 下载 Xposed API 82 (api.xposed.info de.robv.android.xposed:api:82) =="
    mkdir -p libs
    curl -fsSL -o "$XPOSED_JAR" \
        https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar
fi

rm -rf build
mkdir -p build/classes build/dex

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    -A assets \
    -o build/unsigned.apk \
    build/res.zip

echo "== javac (Xposed API 82 仅 compileOnly，不打进 APK) =="
find src src-common -name '*.java' > build/sources.txt
javac -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$ANDROID_JAR" \
    -classpath "$XPOSED_JAR" \
    -d build/classes \
    @build/sources.txt

echo "== d8 =="
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 \
    --output build/dex @build/classes.txt
(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "== zipalign =="
"$BT/zipalign" -p -f 4 build/unsigned.apk build/aligned.apk

echo "== keystore / sign =="
if [ ! -f douyinfav.keystore ]; then
    keytool -genkeypair -keystore douyinfav.keystore \
        -alias gege -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -dname "CN=gege, OU=personal, O=personal, C=CN"
fi
"$BT/apksigner" sign --ks douyinfav.keystore \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --out "$OUT_APK" build/aligned.apk

echo "== verify =="
"$BT/apksigner" verify --verbose "$OUT_APK"
"$BT/aapt" dump badging "$OUT_APK" | head -5
ls -lh "$OUT_APK"
echo "构建完成: $OUT_APK"
