#!/usr/bin/env bash
# 本地无 Gradle 构建：aapt2 + javac + d8 + zipalign + apksigner
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_JAR="${ANDROID_JAR:-/root/workspace/build102/android-35/android.jar}"
if [ -z "${FRAMEWORK_RES:-}" ]; then
  if [ -f /usr/share/android-framework-res/framework-res.apk ]; then
    FRAMEWORK_RES=/usr/share/android-framework-res/framework-res.apk
  else
    FRAMEWORK_RES="$ANDROID_JAR"
  fi
fi
AAPT2_BIN="${AAPT2_BIN:-aapt2}"
R8_JAR="${R8_JAR:-/root/workspace/build102/r8.jar}"
LIBS="$ROOT/libs"
WORK="$ROOT/build-local"
DIST="$ROOT/dist"

VERSION_CODE="${VERSION_CODE:-36}"
VERSION_NAME="${VERSION_NAME:-1.8.1}"
NOLAUNCHER="${NOLAUNCHER:-0}"
# 低系统 / 低框架变体：只影响 module.prop 的 API 版本与产物文件名，同一份代码。
#   VARIANT=low  -> Android 13+ / libxposed API 100（minSdk 33, minApiVersion 100）
#   VARIANT=std  -> 原标准版（minSdk 33, minApiVersion 100 同样可用；低系统标志用于文件名）
VARIANT="${VARIANT:-std}"
MIN_SDK="${MIN_SDK:-33}"
MIN_API_VERSION="${MIN_API_VERSION:-100}"
TARGET_API_VERSION="${TARGET_API_VERSION:-100}"

SUFFIX=""
[ "$NOLAUNCHER" = "1" ] && SUFFIX="-nolauncher"
[ "$VARIANT" = "low" ] && SUFFIX="$SUFFIX-low"
if [ "$VARIANT" = "low" ]; then VAR_TAG="Android13-API100"; else VAR_TAG=""; fi
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/res" "$DIST"
rm -rf "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/res"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/res"

echo "[1/6] aapt2 compile & link"
"$AAPT2_BIN" compile --dir "$ROOT/app/src/main/res" -o "$WORK/res/compiled.zip"
python3 - "$ROOT/app/src/main/AndroidManifest.xml" "$WORK/AndroidManifest.xml" <<'PY'
import os, sys, re
src, dst = sys.argv[1], sys.argv[2]
s = open(src, encoding="utf-8").read()
if os.environ.get("NOLAUNCHER") == "1":
    # 无桌面图标版：去掉 LAUNCHER 入口，模块只在 LSPosed 列表里出现
    s = re.sub(r"\s*<category android:name=\"android\.intent\.category\.LAUNCHER\" />", "", s)
if 'package=' not in s.split('<application', 1)[0]:
    s = s.replace('<manifest xmlns:android="http://schemas.android.com/apk/res/android"',
                  '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.github.etapurge"', 1)
open(dst, "w", encoding="utf-8").write(s)
PY
"$AAPT2_BIN" link -o "$WORK/base.apk" \
  -I "$FRAMEWORK_RES" \
  --manifest "$WORK/AndroidManifest.xml" \
  -A "$ROOT/app/src/main/assets" \
  --java "$WORK/gen" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version 35 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --auto-add-overlay \
  "$WORK/res/compiled.zip"

echo "[2/6] javac"
CP="$ANDROID_JAR:$LIBS/libxposed-api-102.jar:$LIBS/libxposed-service-102.jar:$LIBS/dexkit-2.3.1.jar:$LIBS/kotlin-stdlib-2.0.21.jar:$LIBS/flatbuffers-java-23.5.26.jar:$LIBS/hiddenapibypass-6.2.jar"
find "$ROOT/app/src/main/java" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
javac -nowarn -encoding UTF-8 -source 17 -target 17 \
  -classpath "$CP" -d "$WORK/classes" @"$WORK/sources.txt"

echo "[3/6] d8"
jar cf "$WORK/classes.jar" -C "$WORK/classes" .
java -cp "$R8_JAR" com.android.tools.r8.D8 \
  --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
  --output "$WORK/dex" \
  "$WORK/classes.jar" \
  "$LIBS/libxposed-service-102.jar" \
  "$LIBS/dexkit-2.3.1.jar" \
  "$LIBS/kotlin-stdlib-2.0.21.jar" \
  "$LIBS/flatbuffers-java-23.5.26.jar" \
  "$LIBS/hiddenapibypass-6.2.jar"

echo "[4/6] package apk"
export MIN_API_VERSION TARGET_API_VERSION VARIANT
python3 - "$WORK" "$ROOT" "$DIST/etapurge-$VERSION_NAME$SUFFIX-unsigned.apk" <<'PY'
import os, sys, zipfile, shutil
work, root, out = sys.argv[1], sys.argv[2], sys.argv[3]
base = os.path.join(work, "base.apk")
shutil.copyfile(base, out)
extra = []
for name in sorted(os.listdir(os.path.join(work, "dex"))):
    if name.endswith(".dex"):
        extra.append((os.path.join(work, "dex", name), name, zipfile.ZIP_STORED))
res_dir = os.path.join(root, "app/src/main/resources/META-INF/xposed")
for name in ("module.prop", "java_init.list", "scope.list"):
    path = os.path.join(res_dir, name)
    if not os.path.exists(path):
        continue
    if name == "module.prop":
        txt = open(path, encoding="utf-8").read()
        import re as _re
        txt = _re.sub(r"^minApiVersion=.*$", "minApiVersion=" + os.environ.get("MIN_API_VERSION", "100"), txt, flags=_re.M)
        txt = _re.sub(r"^targetApiVersion=.*$", "targetApiVersion=" + os.environ.get("TARGET_API_VERSION", "100"), txt, flags=_re.M)
        tmp = path + ".variant"
        open(tmp, "w", encoding="utf-8").write(txt)
        path = tmp
    extra.append((path, "META-INF/xposed/" + name, zipfile.ZIP_DEFLATED))
for abi, src in (("arm64-v8a", "libdexkit-arm64.so"), ("x86_64", "libdexkit-x86_64.so")):
    extra.append((os.path.join(root, "libs", src), "lib/%s/libdexkit.so" % abi, zipfile.ZIP_STORED))
with zipfile.ZipFile(out, "a") as z:
    existing = set(z.namelist())
    for src, arc, comp in extra:
        if arc in existing:
            continue
        z.write(src, arc, compress_type=comp)
# Android 11+ 要求 resources.arsc 未压缩存储；aapt2 link 产出的 base.apk
# 里它是 deflated 的，必须重写成 STORED，否则全新安装报 -124。
import tempfile
tmp = out + ".repack"
STORE_EXT = (".arsc", ".so", ".dex")
with zipfile.ZipFile(out) as zin, zipfile.ZipFile(tmp, "w") as zout:
    infos = zin.infolist()
    # resources.arsc 排在首位，便于 zipalign 对齐到 4 字节边界
    infos.sort(key=lambda i: (0 if i.filename == "resources.arsc" else
                              1 if i.filename.endswith(STORE_EXT) else 2,
                              i.filename))
    for zi in infos:
        data = zin.read(zi.filename)
        stored = zi.filename.endswith(STORE_EXT)
        nzi = zipfile.ZipInfo(zi.filename, date_time=zi.date_time)
        nzi.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
        nzi.external_attr = zi.external_attr
        zout.writestr(nzi, data)
os.replace(tmp, out)
print("packaged (arsc STORED)", out)
PY

echo "[5/6] zipalign & sign"
zipalign -f -p 4 "$DIST/etapurge-$VERSION_NAME$SUFFIX-unsigned.apk" "$WORK/aligned.apk"
# 优先用仓库内的发布签名，保证 CI 产物能覆盖安装已发布版本
DEFAULT_KS="$ROOT/signing/etapurge.keystore"
[ -f "$DEFAULT_KS" ] || DEFAULT_KS="$ROOT/build-local/etapurge.keystore"
KEYSTORE="${KEYSTORE:-$DEFAULT_KS}"
KS_PASS="${KS_PASS:-android}"
KS_ALIAS="${KS_ALIAS:-etapurge}"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=Eta Purge,O=Local,C=CN" >/dev/null 2>&1
fi
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$DIST/etapurge-$VERSION_NAME$SUFFIX.apk" "$WORK/aligned.apk"

echo "[6/6] verify"
apksigner verify --verbose "$DIST/etapurge-$VERSION_NAME$SUFFIX.apk" | head -12
"$AAPT2_BIN" dump badging "$DIST/etapurge-$VERSION_NAME$SUFFIX.apk" | head -4
ls -la "$DIST/etapurge-$VERSION_NAME$SUFFIX.apk"
