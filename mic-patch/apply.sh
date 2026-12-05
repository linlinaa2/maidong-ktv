#!/usr/bin/env bash
# 把补丁文件铺进 maidong-ktv 源码树（只新增文件，不动任何既有文件）。
# 用法: ./apply.sh /path/to/maidong-ktv
set -euo pipefail
cd "$(dirname "$0")"

TARGET="${1:-}"
if [ -z "$TARGET" ] || [ ! -d "$TARGET/app/src/main" ]; then
  echo "用法: ./apply.sh /path/to/maidong-ktv  (要指向仓库根目录, 里面要有 app/src/main)"
  exit 1
fi

cp -v src/app/src/main/java/com/local/ktv/MicBridgeServer.kt "$TARGET/app/src/main/java/com/local/ktv/"
cp -v src/app/src/main/java/com/local/ktv/MicPlayback.kt   "$TARGET/app/src/main/java/com/local/ktv/"
mkdir -p "$TARGET/app/src/main/assets/mobile"
cp -v src/app/src/main/assets/mobile/mic.html "$TARGET/app/src/main/assets/mobile/"
cp -v src/app/src/main/assets/mobile/mic.js   "$TARGET/app/src/main/assets/mobile/"

echo
if [ -f src/app/src/main/assets/mic.p12 ]; then
  cp -v src/app/src/main/assets/mic.p12 "$TARGET/app/src/main/assets/"
  [ -f src/app/src/main/assets/mic.crt ] && cp -v src/app/src/main/assets/mic.crt "$TARGET/app/src/main/assets/"
else
  echo "!! 缺 assets/mic.p12 —— 先跑 certs/make-cert.sh 生成证书, 再重跑本脚本"
fi

echo
echo "文件已铺好。剩下 MainActivity 的 3 处接线(必改) + 1 处二维码入口(可选), 见:"
echo "  MainActivity-接线.md"
echo
echo "然后编译:"
echo "  cd $TARGET && ./gradlew assembleRelease"
