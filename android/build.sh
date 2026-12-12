#!/bin/bash
# 直接用 aapt2 + javac + d8 + apksigner 构建，不依赖 Gradle 和网络
# 兼容两种环境：Linux（/opt/android-sdk）和 Windows 的 Git Bash（/d/android-sdk）
set -e
cd "$(dirname "$0")"
HERE=$(pwd)

# ---- 找 Android SDK：环境变量优先，其次常见位置 ----
SDK="${ANDROID_SDK:-}"
if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools/34.0.0" ]; then
  for cand in /opt/android-sdk /d/android-sdk /c/android-sdk /d/tools/android-sdk; do
    if [ -d "$cand/build-tools/34.0.0" ]; then SDK="$cand"; break; fi
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools/34.0.0" ]; then
  echo "!! 找不到 Android SDK，请把 ANDROID_SDK 设成 SDK 根目录"
  exit 1
fi

# ---- 找 JDK：javac 不在 PATH 就去 /d/jdk、/c/jdk 下翻一层 ----
if ! command -v javac >/dev/null 2>&1; then
  for b in /d/jdk/*/bin /c/jdk/*/bin "${JAVA_HOME:-/nonexistent}/bin"; do
    if [ -x "$b/javac" ] || [ -x "$b/javac.exe" ]; then
      JAVA_HOME=$(dirname "$b")
      PATH="$b:$PATH"
      export JAVA_HOME
      break
    fi
  done
fi
if ! command -v javac >/dev/null 2>&1; then
  echo "!! 找不到 javac，请把 JAVA_HOME 指向 JDK 目录"
  exit 1
fi

BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"

# Windows 的 build-tools 里是 aapt2.exe / d8.bat / apksigner.bat，
# Git Bash 只会自动补 .exe，.bat 得自己认
pick() {
  if [ -f "$1" ]; then echo "$1"
  elif [ -f "$1.exe" ]; then echo "$1.exe"
  elif [ -f "$1.bat" ]; then echo "$1.bat"
  else echo "$1"; fi
}
AAPT2=$(pick "$BT/aapt2")
D8=$(pick "$BT/d8")
ZIPALIGN=$(pick "$BT/zipalign")
APKSIGNER=$(pick "$BT/apksigner")
OUT=build
VER_NAME=$(grep -o 'android:versionName="[^"]*"' AndroidManifest.xml | head -1 | sed 's/.*="//;s/"//')
VER_CODE=$(grep -o 'android:versionCode="[^"]*"' AndroidManifest.xml | head -1 | sed 's/.*="//;s/"//')

# Windows 的 Git Bash 一般没有 zip，用 JDK 自带的 jar 顶上（APK 本身就是 zip）
HAVE_ZIP=1
command -v zip >/dev/null 2>&1 || HAVE_ZIP=0

echo "SDK : $SDK"
echo "JDK : ${JAVA_HOME:-PATH 里的 javac}"
echo "zip : $([ $HAVE_ZIP = 1 ] && echo 有 || echo 没有，改用 jar)"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/res"

echo "== 1/6 编译资源"
"$AAPT2" compile --dir res -o "$OUT/res.zip"

echo "== 2/6 链接资源与清单（版本 $VER_NAME / $VER_CODE）"
"$AAPT2" link \
  -o "$OUT/app.apk" \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --version-code "$VER_CODE" \
  --version-name "$VER_NAME" \
  -A assets \
  "$OUT/res.zip"

echo "== 3/6 编译 Java"
find src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
# Windows 的 javac 只认 D:\ 这种路径，且 classpath 分隔符是分号；
# Git Bash 的 cygpath 用来转，Linux 上走原来的冒号
if command -v cygpath >/dev/null 2>&1; then
  CP="$(cygpath -w "$PLATFORM");$(cygpath -w "$HERE/libs")/*"
else
  CP="$PLATFORM:$HERE/libs/*"
fi
echo "classpath: $CP"
# JDK 17 不再支持 -bootclasspath，用 -classpath 指向 android.jar 即可
if ! javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -classpath "$CP" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1; then
  grep -v "bootstrap class path" "$OUT/javac.log" || true
  echo "!! Java 编译失败，已中止（不要打这种包）"
  exit 1
fi
grep -v "bootstrap class path\|source value 8\|target value 8\|警告" "$OUT/javac.log" || true
if [ ! -f "$OUT/classes/com/steplink/collector/MainActivity.class" ]; then
  echo "!! Java 编译失败，已中止"
  exit 1
fi

echo "== 4/6 转 dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$D8" --lib "$PLATFORM" --min-api 24 --release --output "$OUT/dex" \
  @"$OUT/classes.txt" "$HERE"/libs/*.jar

echo "== 5/6 打包"
cp "$OUT/app.apk" "$OUT/unsigned.apk"
if [ $HAVE_ZIP = 1 ]; then
  ( cd "$OUT/dex" && zip -q -X ../unsigned.apk classes.dex )
else
  ( cd "$OUT/dex" && jar ufM ../unsigned.apk classes.dex )
fi
cd "$OUT"
# 原生库按 lib/<abi>/ 打进去，zipalign -p 4 会对齐
if [ -d "$HERE/jniLibs" ]; then
  mkdir -p lib
  cp -r "$HERE/jniLibs/." lib/
  if [ $HAVE_ZIP = 1 ]; then
    zip -q -X -r unsigned.apk lib
  else
    jar ufM unsigned.apk lib
  fi
fi
cd "$HERE"
"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== 6/6 签名"
KS="$HERE/keystore/steplink.jks"
if [ ! -f "$KS" ]; then
  mkdir -p "$HERE/keystore"
  keytool -genkeypair -v -keystore "$KS" -storepass steplink123 \
    -keypass steplink123 -alias steplink -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=StepLink, OU=Amoo, O=StepLink, L=Shanghai, ST=Shanghai, C=CN" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:steplink123 \
  --key-pass pass:steplink123 --out "StepLink-Collector-v$VER_NAME.apk" "$OUT/aligned.apk"
"$APKSIGNER" verify --print-certs "StepLink-Collector-v$VER_NAME.apk" | head -3

mkdir -p dist && cp "StepLink-Collector-v$VER_NAME.apk" dist/
ls -lh "StepLink-Collector-v$VER_NAME.apk"
echo "构建完成：$(pwd)/StepLink-Collector-v$VER_NAME.apk"
