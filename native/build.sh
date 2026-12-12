#!/bin/sh
# 三端统一打包。参数写死在这里，别再手敲 go build ——
# 中转端漏了 -X main.defaultMode=relay，跑起来就是电脑端界面（踩过一次）。
set -e

cd "$(dirname "$0")"
ROOT=$(cd .. && pwd)
VER=$(grep -o 'const version = "[^"]*"' main.go | head -1 | sed 's/.*"\(.*\)"/\1/')
DIST="$ROOT/dist-v$VER"
export PATH="$PATH:/usr/local/go/bin"

mkdir -p "$DIST"

echo "== 电脑端 v$VER =="
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath \
  -ldflags "-H windowsgui -s -w -X main.defaultMode=lan" \
  -tags steplink_gui -o "$DIST/StepLink-v$VER.exe" .

echo "== 中转端 v$VER =="
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath \
  -ldflags "-H windowsgui -s -w -X main.defaultMode=relay" \
  -tags steplink_gui -o "$DIST/StepLink-Relay-v$VER.exe" .

echo "== 安卓 v$VER =="
cd "$ROOT/android" && ANDROID_SDK=/root/android-sdk sh build.sh

echo "== 自检 =="
cd "$ROOT"
python3 tools/check_dist.py "$DIST"


echo "== 中转端实跑校验（有 wine 才跑）=="
python3 tools/check_mode.py "$DIST/StepLink-Relay-v$VER.exe" || echo "  注意：中转端模式没验过，装机前手动确认一次"

echo "== 发布到中转站（程序里点更新读的就是这里）=="
NOTES=$(git -C "$ROOT" log -1 --format=%s 2>/dev/null || echo "")
sh "$ROOT/tools/publish.sh" "$VER" "$NOTES" || echo "  注意：发布没过，程序里点更新查不到这版，先修好再交"

echo "产物目录：$DIST"
