#!/usr/bin/env bash
# 生成手机话筒用的自签证书(必须在你编译 APK 的那台机器上跑一次, 需要 JDK 17 的 keytool)。
#
# 产出:
#   ../src/app/src/main/assets/mic.p12   服务端密钥库(PKCS12), 应用打包进 APK 使用
#   ../src/app/src/main/assets/mic.crt   同一张证书, 手机访问 https://<电视IP>:8788/mic.crt 可直接下载
#   mic.crt                              本地留一份, 用于「装成手机信任的 CA」彻底消掉不安全警告
#
# 注意: 这是自签证书, 只用于局域网内自己家电视。私钥随 APK 分发, 不要当公网证书用。
set -euo pipefail
cd "$(dirname "$0")"

ALIAS=mic
PASS=maidongmic            # 必须和 MicBridgeServer.kt 里的 KEYSTORE_PASS 一致
ASSET_DIR=../src/app/src/main/assets
P12="$ASSET_DIR/mic.p12"

command -v keytool >/dev/null || { echo "找不到 keytool, 请先装 JDK 17"; exit 1; }

rm -f "$P12" mic.crt "$ASSET_DIR/mic.crt"

keytool -genkeypair -v \
  -keystore "$P12" -storetype PKCS12 \
  -storepass "$PASS" -keypass "$PASS" \
  -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 3650 -sigalg SHA256withRSA \
  -dname "CN=MaidongMic, O=Maidong KTV, C=CN" \
  -ext "BC=ca:true" \
  -ext "KU=digitalSignature,keyEncipherment,keyCertSign" \
  -ext "EKU=serverAuth" \
  -ext "SAN=DNS:mic.local,DNS:localhost,IP:127.0.0.1"

keytool -exportcert -rfc -alias "$ALIAS" -keystore "$P12" -storepass "$PASS" -file mic.crt
cp mic.crt "$ASSET_DIR/mic.crt"

echo
echo "完成:"
echo "  密钥库  $P12"
echo "  证书    mic.crt  (已复制到 $ASSET_DIR/mic.crt)"
echo
echo "手机装证书(可选, 装了就没有「不安全」警告):"
echo "  1) 手机浏览器打开 https://<电视IP>:8788/mic.crt 下载"
echo "  2) 设置 → 安全 → 加密与凭据 → 安装证书 → CA 证书 → 选刚下载的文件"
echo "  3) 不装也行: 浏览器里点「高级 → 继续前往」一样能用"
