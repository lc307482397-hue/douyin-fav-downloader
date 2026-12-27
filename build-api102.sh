#!/bin/bash
# Modern libxposed API 102 版构建链：aapt2 + javac + d8 + zipalign + apksigner
# 与经典版同包名、同签名，可覆盖安装；不要两个版本同时启用（同包名本来也只能装一个）。
# 前置：Temurin JDK 17 与 Android SDK（platform 34 / build-tools 34.0.0）
# 请设置 JAVA_HOME（JDK 17）与 ANDROID_HOME（Android SDK）。
# libxposed api 102 jar 在 libs/libxposed-api-102.jar，仅 compileOnly；
# 仓库不含二进制 jar，缺失时脚本自动从 Maven 中央仓库
# io.github.libxposed:api:102.0.0 下载 AAR 并提取 classes.jar。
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
LIBXPOSED_JAR="libs/libxposed-api-102.jar"
OUT_APK="build/douyin-fav-v1.12-api102.apk"
KS_PASS="${KEYSTORE_PASSWORD:-}"
if [ -z "$KS_PASS" ]; then echo "请先设置环境变量 KEYSTORE_PASSWORD（你自己的 keystore 密码）" >&2; exit 1; fi

if [ ! -f "$LIBXPOSED_JAR" ]; then
    echo "== 下载 libxposed api 102 (Maven 中央 io.github.libxposed:api:102.0.0) =="
    mkdir -p libs
    curl -fsSL -o libs/api-102.0.0.aar \
        https://repo1.maven.org/maven2/io/github/libxposed/api/102.0.0/api-102.0.0.aar
    python3 -c "import zipfile; z=zipfile.ZipFile('libs/api-102.0.0.aar'); open('libs/libxposed-api-102.jar','wb').write(z.read('classes.jar'))"
    rm -f libs/api-102.0.0.aar
fi

rm -rf build-api102
mkdir -p build-api102/classes build-api102/dex

echo "== aapt2 compile/link (无经典版 assets/xposed_init 与 meta-data) =="
"$BT/aapt2" compile --dir res -o build-api102/res.zip
"$BT/aapt2" link -I "$ANDROID_JAR" \
    --manifest AndroidManifest-api102.xml \
    -o build-api102/unsigned.apk \
    build-api102/res.zip

echo "== javac (libxposed API 102 仅 compileOnly，不打进 APK) =="
find src-api102 src-common -name '*.java' > build-api102/sources.txt
echo "src/com/gege/douyinfav/MainActivity.java" >> build-api102/sources.txt
javac -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$ANDROID_JAR" \
    -classpath "$LIBXPOSED_JAR" \
    -d build-api102/classes \
    @build-api102/sources.txt

echo "== d8 =="
find build-api102/classes -name '*.class' > build-api102/classes.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 \
    --output build-api102/dex @build-api102/classes.txt
(cd build-api102/dex && zip -q ../unsigned.apk classes.dex)

echo "== 塞入 META-INF/xposed 元数据 =="
(cd resources-api102 && zip -q -r ../build-api102/unsigned.apk META-INF/xposed)

echo "== zipalign =="
"$BT/zipalign" -p -f 4 build-api102/unsigned.apk build-api102/aligned.apk

echo "== sign (自备 keystore，密码走环境变量 KEYSTORE_PASSWORD) =="
if [ ! -f douyinfav.keystore ]; then
    keytool -genkeypair -keystore douyinfav.keystore \
        -alias douyinfav -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -dname "CN=douyinfav, OU=personal, O=personal, C=CN"
fi
"$BT/apksigner" sign --ks douyinfav.keystore \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --out "$OUT_APK" build-api102/aligned.apk

echo "== verify =="
"$BT/apksigner" verify --verbose "$OUT_APK"
"$BT/aapt" dump badging "$OUT_APK" | head -5
unzip -l "$OUT_APK"
ls -lh "$OUT_APK"
echo "构建完成: $OUT_APK"
