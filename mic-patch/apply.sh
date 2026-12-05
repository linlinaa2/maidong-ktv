#!/usr/bin/env bash
# 把补丁文件铺进 maidong-ktv 源码树（只新增文件，不动任何既有文件）。
# 用法:
#   ./apply.sh /path/to/maidong-ktv      # 绝对路径
#   bash mic-patch/apply.sh .            # 在仓库根目录跑, 相对路径也行
set -euo pipefail

usage() {
  echo "用法: ./apply.sh /path/to/maidong-ktv  (要指向仓库根目录, 里面要有 app/src/main)"
  echo "  例: bash mic-patch/apply.sh ."
}

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

TARGET_ARG="${1:-}"
if [ -z "$TARGET_ARG" ]; then
  usage
  exit 1
fi
# 先把目标解析成绝对路径(相对路径是相对"你敲命令的地方", 不是相对本脚本)
if ! TARGET="$(cd "$TARGET_ARG" 2>/dev/null && pwd)"; then
  echo "目录不存在: $TARGET_ARG"
  usage
  exit 1
fi
if [ ! -d "$TARGET/app/src/main" ]; then
  echo "这个目录里没有 app/src/main: $TARGET"
  usage
  exit 1
fi

cd "$SCRIPT_DIR"

cp -v src/app/src/main/java/com/local/ktv/MicBridgeServer.kt "$TARGET/app/src/main/java/com/local/ktv/"
cp -v src/app/src/main/java/com/local/ktv/MicPlayback.kt   "$TARGET/app/src/main/java/com/local/ktv/"
cp -v src/app/src/main/java/com/local/ktv/MicClientActivity.kt "$TARGET/app/src/main/java/com/local/ktv/"
mkdir -p "$TARGET/app/src/main/assets/mobile"
cp -v src/app/src/main/assets/mobile/mic.html "$TARGET/app/src/main/assets/mobile/"
cp -v src/app/src/main/assets/mobile/mic.js   "$TARGET/app/src/main/assets/mobile/"

echo
mkdir -p "$TARGET/app/src/main/assets"
HAVE_CERT=1
for f in mic_key.der mic_cert.der mic.crt; do
  if [ -f "src/app/src/main/assets/$f" ]; then
    cp -v "src/app/src/main/assets/$f" "$TARGET/app/src/main/assets/"
  else
    HAVE_CERT=0
  fi
done
# 老版残留的 p12(有就兼容带上, 新代码用不到)
[ -f src/app/src/main/assets/mic.p12 ] && cp -v src/app/src/main/assets/mic.p12 "$TARGET/app/src/main/assets/"
if [ "$HAVE_CERT" = 0 ]; then
  echo "!! 缺 assets/mic_key.der / mic_cert.der / mic.crt —— 先跑 certs/make-cert.sh 生成证书, 再重跑本脚本"
fi

echo
echo "文件已铺好。接着改 MainActivity(5 处接线):"
echo "  python3 patch_main_activity.py $TARGET/app/src/main/java/com/local/ktv/MainActivity.kt"
echo "  或照 MainActivity-接线.md 手工改"
echo
echo "然后编译:"
echo "  cd $TARGET && ./gradlew assembleDebug    # release 会被 lint NewApi 阻断"

# 改名: 让话筒版和原版图标名字不一样, 免得装了分不清(App 里叫「麦动」)。
STRINGS="$TARGET/app/src/main/res/values/strings.xml"
if [ -f "$STRINGS" ]; then
  if grep -q '<string name="app_name">麦动</string>' "$STRINGS"; then
    python3 - "$STRINGS" <<'PYEOF'
import io,sys
p=sys.argv[1]
s=io.open(p,encoding='utf-8').read()
s=s.replace('<string name="app_name">麦动</string>','<string name="app_name">麦动·话筒版</string>')
io.open(p,'w',encoding='utf-8').write(s)
PYEOF
    echo "已改应用名: 麦动 -> 麦动·话筒版"
  else
    echo "应用名已是自定义或结构不同, 跳过改名"
  fi
fi
