#!/bin/bash
# RecentsGuard 构建脚本（可移植）
#
# 两种运行环境：
#   1. CI / 常规 Linux（x86_64）：使用 aapt2 + d8 + apksigner
#   2. aarch64 Android（本机 proot）：官方 aapt2 只有 x86-64，自动降级为
#      aapt v0.2 + android-29 资源表（代价：主题不跟深色、FGS 类型用 dataSync）
#
# 可用的环境变量：
#   ANDROID_SDK_ROOT / ANDROID_HOME    SDK 路径
#   VERSION_CODE / VERSION_NAME        覆盖版本（CI 用 tag 传入）
#   KEYSTORE / KEYSTORE_PASSWORD       签名密钥与其口令
#   KEY_ALIAS                          密钥别名（默认 rg）
#   SHIZUKU_API / SHIZUKU_PROVIDER / SHIZUKU_AIDL
#                                      三个 jar 路径（CI 中由脚本下载）
set -e

PROJ=$(cd "$(dirname "$0")" && pwd)
BUILD=$PROJ/build

# ---------- SDK 定位 ----------
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/root/android-sdk}}
BT=$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
BT=${BT%/}
if [ -z "$BT" ] || [ ! -d "$BT" ]; then
    echo "错误：找不到 build-tools，请设置 ANDROID_SDK_ROOT" >&2
    exit 1
fi
# build-tools 36 在某些发行包中多套一层 android-16 目录
if [ -f "$BT/android-16/d8" ]; then BT="$BT/android-16"; fi

PLATFORM=""
for v in 36 35 34 33; do
    cand=$(find "$SDK/platforms/android-$v"* -maxdepth 2 -name android.jar 2>/dev/null | head -1)
    if [ -n "$cand" ]; then PLATFORM="$cand"; break; fi
done
if [ -z "$PLATFORM" ]; then
    echo "错误：找不到 platforms/android-*/android.jar" >&2
    exit 1
fi

echo "SDK       : $SDK"
echo "build-tools: $BT"
echo "platform  : $PLATFORM"

# ---------- 工具选择 ----------
# aapt2 必须能被实际调用，且能读取目标平台的资源表。
# aarch64 上官方二进制会 Exec format error；Debian 的 0.2 版读不了新资源表。
AAPT2_BIN=""
probe_aapt2() {
    local bin=$1 tmp
    [ -z "$bin" ] && return 1
    [ -x "$bin" ] || command -v "$bin" >/dev/null 2>&1 || return 1
    tmp=$(mktemp -d)
    mkdir -p "$tmp/res/values"
    printf '%s\n' '<?xml version="1.0" encoding="utf-8"?>' \
        '<resources><string name="probe">x</string></resources>' \
        > "$tmp/res/values/p.xml"
    # 探测必须自包含：用一个只引用自身资源的最小 Manifest，
    # 不能用项目真实 Manifest（它引用 @string/app_name 等，会因资源缺失而误判失败）
    cat > "$tmp/AndroidManifest.xml" <<'PROBE'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="probe.app">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35" />
    <application android:label="@string/probe" />
</manifest>
PROBE
    if "$bin" compile --dir "$tmp/res" -o "$tmp/c.zip" >/dev/null 2>&1 &&
       "$bin" link -o "$tmp/o.apk" -I "$PLATFORM" \
            --manifest "$tmp/AndroidManifest.xml" \
            "$tmp/c.zip" >/dev/null 2>&1; then
        rm -rf "$tmp"
        return 0
    fi
    rm -rf "$tmp"
    return 1
}
if probe_aapt2 "$BT/aapt2"; then
    AAPT2_BIN="$BT/aapt2"
elif probe_aapt2 "$(command -v aapt2 2>/dev/null)"; then
    AAPT2_BIN=$(command -v aapt2)
fi
AAPT2_OK=0
[ -n "$AAPT2_BIN" ] && AAPT2_OK=1
echo "aapt2     : ${AAPT2_BIN:-不可用，将降级为 aapt v0.2}"

D8="$BT/d8"
[ -x "$D8" ] || { echo "错误：找不到 d8" >&2; exit 1; }

# 这些工具在 aarch64 上可能是 x86 二进制，逐个探测可用性
# zipalign 没有可靠的版本探测，直接用一个小 zip 试跑一次
pick_zipalign() {
    local c tmp
    for c in "$@"; do
        [ -z "$c" ] && continue
        [ -x "$c" ] || command -v "$c" >/dev/null 2>&1 || continue
        tmp=$(mktemp -d)
        printf 'x' > "$tmp/a"
        ( cd "$tmp" && zip -q t.zip a ) 2>/dev/null
        if [ -f "$tmp/t.zip" ] &&
           "$c" -f -p 4 "$tmp/t.zip" "$tmp/o.zip" >/dev/null 2>&1; then
            rm -rf "$tmp"; echo "$c"; return 0
        fi
        rm -rf "$tmp"
    done
    return 1
}

# apksigner 是 java 脚本，支持 --version
pick_apksigner() {
    local c
    for c in "$@"; do
        [ -z "$c" ] && continue
        if [ -x "$c" ] || command -v "$c" >/dev/null 2>&1; then
            if "$c" --version >/dev/null 2>&1; then
                echo "$c"; return 0
            fi
        fi
    done
    return 1
}

ZIPALIGN=$(pick_zipalign "$BT/zipalign" "$(command -v zipalign 2>/dev/null)") || ZIPALIGN=""
APKSIGNER=$(pick_apksigner "$BT/apksigner" "$(command -v apksigner 2>/dev/null)") || APKSIGNER=""
echo "zipalign  : ${ZIPALIGN:-不可用，将跳过对齐}"
echo "apksigner : ${APKSIGNER:-不可用，将输出未签名包}"

# ---------- Shizuku 依赖 ----------
SHZ_VER=13.1.5
M=https://repo1.maven.org/maven2/dev/rikka/shizuku
DEPS=${SHIZUKU_DEPS_DIR:-$BUILD/deps}
mkdir -p "$DEPS"

fetch_jar() {
    # $1=artifact  $2=目标变量名
    local art=$1 dst=$DEPS/$1.jar
    if [ ! -f "$dst" ]; then
        echo "    下载 $art $SHZ_VER"
        curl -sSL --max-time 120 -o "$DEPS/$art.aar" \
            "$M/$art/$SHZ_VER/$art-$SHZ_VER.aar"
        mkdir -p "$DEPS/$art"
        ( cd "$DEPS/$art" && unzip -o -q "../$art.aar" classes.jar )
        cp "$DEPS/$art/classes.jar" "$dst"
    fi
}

echo "==> 准备 Shizuku 依赖"
if [ -n "$SHIZUKU_API" ] && [ -f "$SHIZUKU_API" ]; then
    echo "    使用外部指定的 jar"
else
    fetch_jar api
    fetch_jar provider
    fetch_jar aidl
    SHIZUKU_API=$DEPS/api.jar
    SHIZUKU_PROVIDER=$DEPS/provider.jar
    SHIZUKU_AIDL=$DEPS/aidl.jar
fi

# ---------- 版本 ----------
MANIFEST=$PROJ/app/src/main/AndroidManifest.xml
CUR_VC=$(grep -oE 'android:versionCode="[0-9]+"' "$MANIFEST" | grep -oE '[0-9]+' || echo 0)
CUR_VN=$(grep -oE 'android:versionName="[^"]*"' "$MANIFEST" | sed 's/.*="//; s/"//' || echo 0.1.0)
VC=${VERSION_CODE:-$((CUR_VC + 1))}
VN=${VERSION_NAME:-$CUR_VN}
echo "==> 版本 $VN ($VC)"

# 直接改 Manifest：aapt2 link --version-name 参数在 Manifest 已定义时会被忽略
if [ "$VC" != "$CUR_VC" ] || [ "$VN" != "$CUR_VN" ]; then
    sed -i "s/android:versionCode=\"[^\"]*\"/android:versionCode=\"$VC\"/" "$MANIFEST"
    sed -i "s/android:versionName=\"[^\"]*\"/android:versionName=\"$VN\"/" "$MANIFEST"
fi

rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"
mkdir -p "$BUILD/classes" "$BUILD/dex"

# ---------- 资源与链接 ----------
echo "==> 资源处理"
if [ "$AAPT2_OK" -eq 1 ]; then
    echo "    使用 aapt2（完整特性）"
    "$AAPT2_BIN" compile --dir "$PROJ/app/src/main/res" -o "$BUILD/res.zip"
    "$AAPT2_BIN" link -o "$BUILD/base.apk" \
        -I "$PLATFORM" \
        --manifest "$MANIFEST" \
        --version-code "$VC" --version-name "$VN" \
        --min-sdk-version 26 --target-sdk-version 35 \
        --auto-add-overlay \
        "$BUILD/res.zip"
else
    echo "    使用 aapt v0.2（降级：主题不跟深色，FGS=dataSync）"
    PLATFORM29=$(find "$SDK/platforms/android-29"* -maxdepth 2 -name android.jar 2>/dev/null | head -1)
    if [ ! -f "$PLATFORM29" ]; then
        echo "错误：降级构建需要 android-29 平台库（$PLATFORM29）" >&2
        exit 1
    fi
    # aapt v0.2 读不懂 specialUse（API 34 常量）和自定义 style 的 DayNight 组合，
    # 因此在降级构建时对 Manifest 的临时副本做替换，源码保持标准写法。
    # 后果：本地 APK 不跟随深色主题；Android 15+ 上守护服务会在 6 小时后被限时。
    # CI 使用完整 aapt2，产物不带这些限制。
    DEGRADED_DIR=$BUILD/degraded
    mkdir -p "$DEGRADED_DIR"
    DEGRADED_MANIFEST=$DEGRADED_DIR/AndroidManifest.xml
    python3 - "$MANIFEST" "$DEGRADED_MANIFEST" <<'PATCH'
import sys, pathlib
src, dst = sys.argv[1], sys.argv[2]
s = pathlib.Path(src).read_text(encoding='utf-8')
s = s.replace('android:foregroundServiceType="specialUse"',
              'android:foregroundServiceType="dataSync"')
s = s.replace('android:theme="@style/AppTheme"',
              'android:theme="@android:style/Theme.DeviceDefault.NoActionBar"')
pathlib.Path(dst).write_text(s, encoding='utf-8')
PATCH
    aapt package -f -M "$DEGRADED_MANIFEST" -S "$PROJ/app/src/main/res" \
        -I "$PLATFORM29" -F "$BUILD/base.apk"
fi

# ---------- 编译 ----------
echo "==> 编译 Java"
find "$PROJ/app/src/main/java" -name "*.java" > "$BUILD/sources.txt"
LAMBDA=""
[ -f "$BT/core-lambda-stubs.jar" ] && LAMBDA=":$BT/core-lambda-stubs.jar"
javac -source 8 -target 8 -nowarn \
    -bootclasspath "$PLATFORM$LAMBDA" \
    -classpath "$PLATFORM:$SHIZUKU_API:$SHIZUKU_PROVIDER:$SHIZUKU_AIDL" \
    -d "$BUILD/classes" -encoding UTF-8 \
    @"$BUILD/sources.txt" 2>&1 | grep -vE "^Note:|bootstrap class path|warning" || true

N=$(find "$BUILD/classes" -name "*.class" | wc -l)
echo "    编译出 $N 个 class"
[ "$N" -eq 0 ] && { echo "编译失败" >&2; exit 1; }

# ---------- dex ----------
echo "==> 转 dex"
mkdir -p "$BUILD/libcls/api" "$BUILD/libcls/provider" "$BUILD/libcls/aidl"
( cd "$BUILD/libcls/api" && unzip -o -q "$SHIZUKU_API" )
( cd "$BUILD/libcls/provider" && unzip -o -q "$SHIZUKU_PROVIDER" )
( cd "$BUILD/libcls/aidl" && unzip -o -q "$SHIZUKU_AIDL" )
mapfile -t CLASSFILES < <(find "$BUILD/classes" "$BUILD/libcls" -name "*.class")
"$D8" --release --min-api 26 --output "$BUILD/dex" --lib "$PLATFORM" "${CLASSFILES[@]}"

# ---------- 打包 ----------
echo "==> 打包"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD/dex" && zip -q -j "$BUILD/unsigned.apk" classes.dex )

if [ -n "$ZIPALIGN" ]; then
    "$ZIPALIGN" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
else
    echo "    跳过 zipalign（工具不可用）"
    cp "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
fi

# ---------- 签名 ----------
echo "==> 签名"
KS=${KEYSTORE:-$PROJ/keystore.jks}
KSP=${KEYSTORE_PASSWORD:-recentsguard}
ALIAS=${KEY_ALIAS:-rg}
OUT=$BUILD/RecentsGuard.apk

if [ -f "$KS" ] && [ -n "$APKSIGNER" ]; then
    "$APKSIGNER" sign --ks "$KS" --ks-key-alias "$ALIAS" \
        --ks-pass "pass:$KSP" --key-pass "pass:$KSP" \
        --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
        --out "$OUT" "$BUILD/aligned.apk"
    echo "    已签名"
else
    cp "$BUILD/aligned.apk" "$OUT"
    if [ ! -f "$KS" ]; then
        echo "    警告：未找到密钥，输出未签名 APK"
    else
        echo "    警告：apksigner 不可用，输出未签名 APK"
    fi
fi

echo ""
echo "==> 完成"
ls -lh "$OUT"
if [ -f "$KS" ]; then
    "$APKSIGNER" verify --print-certs "$OUT" 2>/dev/null | grep -m1 "SHA-256 digest" || true
fi
