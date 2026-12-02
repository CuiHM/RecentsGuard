#!/bin/bash
# RecentsGuard 手工构建脚本
# 环境限制：本机 aarch64，Google 官方 aapt2 只有 x86-64，无法执行。
# 因此用 aapt(v0.2) + android-29 资源表做资源处理，javac 用 android-35，
# d8 用 build-tools 36 的 java 脚本版（可跨架构运行）。
set -e

PROJ=/sdcard/DSHWorkspace/other_space/RecentsGuard
SDK=/root/android-sdk
PLATFORM29=$SDK/platforms/android-29/android-10/android.jar
PLATFORM35=$SDK/platforms/android-35/android-35/android.jar
BT=$SDK/build-tools/36/android-16

SHIZUKU_API=/tmp/shizuku-api/classes.jar
SHIZUKU_PROVIDER=/tmp/shizuku-provider.jar
SHIZUKU_AIDL=/tmp/shizuku-aidl.jar

OUT=$PROJ/build
APK=$OUT/RecentsGuard-unsigned.apk
ALIGNED=$OUT/RecentsGuard-aligned.apk
FINAL=$OUT/RecentsGuard.apk

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

echo "==> 1/7 资源处理与链接（aapt-v0.2 + android-29）"
# versionName 固定为 0.1.0；versionCode 每次构建自增，避免覆盖安装被拒
MANIFEST="$PROJ/app/src/main/AndroidManifest.xml"
VERSION_NAME="0.1.0"
CUR_VC=$(grep -oE 'android:versionCode="[0-9]+"' "$MANIFEST" | grep -oE '[0-9]+' || echo 0)
NEW_VC=$((CUR_VC + 1))
sed -i "s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$NEW_VC\"/; s/android:versionName=\"[^\"]*\"/android:versionName=\"$VERSION_NAME\"/" "$MANIFEST"
echo "    版本: $VERSION_NAME (versionCode $NEW_VC)"

aapt package -f \
    -M "$MANIFEST" \
    -S "$PROJ/app/src/main/res" \
    -I "$PLATFORM29" \
    -F "$OUT/base.apk"

echo "==> 2/7 编译 Java（android-35）"
find "$PROJ/app/src/main/java" -name "*.java" > "$OUT/sources.txt"
javac -source 8 -target 8 \
    -nowarn \
    -bootclasspath "$PLATFORM35:$BT/core-lambda-stubs.jar" \
    -classpath "$PLATFORM35:$SHIZUKU_API:$SHIZUKU_PROVIDER:$SHIZUKU_AIDL" \
    -d "$OUT/classes" \
    -encoding UTF-8 \
    @"$OUT/sources.txt" 2>&1 | grep -vE "^Note:|bootstrap class path|warning" || true

CLASS_COUNT=$(find "$OUT/classes" -name "*.class" | wc -l)
echo "    编译出 $CLASS_COUNT 个 class"
[ "$CLASS_COUNT" -eq 0 ] && { echo "编译失败"; exit 1; }

echo "==> 3/7 解包 Shizuku 依赖为 class"
rm -rf "$OUT/libcls" && mkdir -p "$OUT/libcls/api" "$OUT/libcls/provider" "$OUT/libcls/aidl"
(cd "$OUT/libcls/api" && unzip -o -q "$SHIZUKU_API")
(cd "$OUT/libcls/provider" && unzip -o -q "$SHIZUKU_PROVIDER")
(cd "$OUT/libcls/aidl" && unzip -o -q "$SHIZUKU_AIDL")

echo "==> 4/7 转 dex（d8，合并三方 class）"
mapfile -t CLASSFILES < <(find "$OUT/classes" "$OUT/libcls" -name "*.class")
"$BT/d8" --release --min-api 26 --output "$OUT/dex" \
    --lib "$PLATFORM35" \
    "${CLASSFILES[@]}"

echo "==> 5/7 合并 dex 进 APK"
cp "$OUT/base.apk" "$APK"
(cd "$OUT/dex" && zip -q -j "$APK" classes.dex)

echo "==> 6/7 zipalign"
zipalign -f -p 4 "$APK" "$ALIGNED"

echo "==> 7/7 签名（仅 v2 + v3）"
# 密钥必须放在 $OUT 之外，否则每次 clean 都会删掉，导致签名变化、覆盖安装被拒
KS=${RG_KEYSTORE:-$PROJ/keystore.jks}
if [ ! -f "$KS" ]; then
    keytool -genkeypair -v -keystore "$KS" -alias rg \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass recentsguard -keypass recentsguard \
        -dname "CN=RecentsGuard, OU=Dev, O=DSH, L=NA, ST=NA, C=CN" >/dev/null 2>&1
    echo "    已生成新密钥（首次构建）"
else
    echo "    使用已有密钥"
fi
apksigner sign --ks "$KS" --ks-key-alias rg \
    --ks-pass pass:recentsguard --key-pass pass:recentsguard \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "$FINAL" "$ALIGNED"

echo "    证书指纹: $(apksigner verify --print-certs "$FINAL" 2>/dev/null | grep -m1 'SHA-256 digest' | sed 's/.*: //')"

echo ""
echo "==> 构建完成"
ls -lh "$FINAL"
echo "--- 校验 ---"
apksigner verify --verbose "$FINAL" 2>&1 | head -6
