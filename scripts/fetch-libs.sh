#!/usr/bin/env bash
# 下载 scripts/build-local.sh 需要的依赖到 libs/（Gradle 构建不需要此步）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LIBS="$ROOT/libs"
mkdir -p "$LIBS"
cd "$LIBS"

fetch() { # url file
  [ -f "$2" ] && { echo "已有 $2"; return; }
  echo "下载 $2"
  curl -fL --retry 3 --connect-timeout 20 "$1" -o "$2"
}

M=https://repo1.maven.org/maven2
fetch "$M/io/github/libxposed/api/102.0.0/api-102.0.0.aar"            libxposed-api-102.aar
fetch "$M/io/github/libxposed/service/102.0.0/service-102.0.0.aar"    libxposed-service-102.aar
fetch "$M/org/luckypray/dexkit/2.3.1/dexkit-2.3.1.aar"                dexkit-2.3.1.aar
fetch "$M/org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.jar" kotlin-stdlib-2.0.21.jar
fetch "$M/com/google/flatbuffers/flatbuffers-java/23.5.26/flatbuffers-java-23.5.26.jar" flatbuffers-java-23.5.26.jar
fetch "$M/org/lsposed/hiddenapibypass/hiddenapibypass/6.2/hiddenapibypass-6.2.aar" hiddenapibypass-6.2.aar

python3 - <<'PY'
import zipfile, io, os
if os.path.exists("dexkit-2.3.1.aar") and not os.path.exists("dexkit-2.3.1.jar"):
    z = zipfile.ZipFile("dexkit-2.3.1.aar")
    open("dexkit-2.3.1.jar", "wb").write(z.read("classes.jar"))
    for abi, out in (("arm64-v8a", "libdexkit-arm64.so"), ("x86_64", "libdexkit-x86_64.so")):
        open(out, "wb").write(z.read("jni/%s/libdexkit.so" % abi))
if os.path.exists("libxposed-api-102.aar") and not os.path.exists("libxposed-api-102.jar"):
    z = zipfile.ZipFile("libxposed-api-102.aar")
    open("libxposed-api-102.jar", "wb").write(z.read("classes.jar"))
if os.path.exists("libxposed-service-102.aar") and not os.path.exists("libxposed-service-102.jar"):
    z = zipfile.ZipFile("libxposed-service-102.aar")
    open("libxposed-service-102.jar", "wb").write(z.read("classes.jar"))
if os.path.exists("hiddenapibypass-6.2.aar") and not os.path.exists("hiddenapibypass-6.2.jar"):
    z = zipfile.ZipFile("hiddenapibypass-6.2.aar")
    open("hiddenapibypass-6.2.jar", "wb").write(z.read("classes.jar"))
PY
echo "libs/ 就绪"
