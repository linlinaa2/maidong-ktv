#!/usr/bin/env bash
# 生成手机话筒用的自签证书(在编译 APK 的机器上跑, 只要 openssl, 不再需要 JDK)。
#
# 为什么不用 keytool 的 PKCS12:
#   JDK 17 的 keytool 生成 PKCS12 时默认用 HmacPBESHA256 / PBES2 保护密钥库,
#   Android 自带的 BouncyCastle 解不了这种 MAC, 运行时报
#     InvalidKeyException: No installed provider supports this key: ...PKCS12Key
#   所以这里改成「裸」的 DER 私钥 + DER 证书, 由 MicBridgeServer 在内存里
#   自己拼一个 KeyStore, 完全不经过 PKCS12 MAC 解析 —— 老 Android(4.4/5.x) 也吃得下。
#
# 产出(都在 assets/ 下, 随 APK 打包):
#   mic_key.der    私钥 (PKCS#8, 未加密 DER)
#   mic_cert.der   服务端证书 (X.509 DER)
#   mic.crt        同一张证书的 PEM, 手机访问 https://<电视IP>:8788/mic.crt 可直接下载安装
#
# 注意: 自签证书, 只给自家局域网电视用。私钥随 APK 分发, 不要当公网证书。
set -euo pipefail
cd "$(dirname "$0")"

ASSET_DIR=../src/app/src/main/assets
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v openssl >/dev/null || { echo "找不到 openssl"; exit 1; }

mkdir -p "$ASSET_DIR"
rm -f "$ASSET_DIR/mic_key.der" "$ASSET_DIR/mic_cert.der" "$ASSET_DIR/mic.crt"

cat > "$TMP/openssl.cnf" <<'CNF'
[req]
distinguished_name = dn
x509_extensions = v3
prompt = no
[dn]
CN = MaidongMic
O = Maidong KTV
C = CN
[v3]
basicConstraints = critical,CA:TRUE
keyUsage = critical,digitalSignature,keyEncipherment,keyCertSign
extendedKeyUsage = serverAuth
subjectAltName = DNS:mic.local,DNS:localhost,IP:127.0.0.1
CNF

# 私钥落盘用 .pem 名字, 且建在临时目录, 跑完即删
openssl req -x509 -newkey rsa:2048 -sha256 -days 3650 -nodes \
  -keyout "$TMP/mic_priv.pem" -out "$ASSET_DIR/mic.crt" \
  -config "$TMP/openssl.cnf" >/dev/null 2>&1

openssl pkcs8 -topk8 -nocrypt -in "$TMP/mic_priv.pem" -outform DER -out "$ASSET_DIR/mic_key.der"
openssl x509 -in "$ASSET_DIR/mic.crt" -outform DER -out "$ASSET_DIR/mic_cert.der"

openssl x509 -in "$ASSET_DIR/mic.crt" -noout -subject -dates -ext subjectAltName || true

echo
echo "完成:"
ls -l "$ASSET_DIR/mic_key.der" "$ASSET_DIR/mic_cert.der" "$ASSET_DIR/mic.crt"
echo
echo "手机装证书(可选, 装了就没「不安全」警告):"
echo "  1) 手机浏览器打开 https://<电视IP>:8788/mic.crt 下载"
echo "  2) 设置 → 安全 → 加密与凭据 → 安装证书 → CA 证书 → 选刚下载的文件"
echo "  3) 不装也行: 浏览器点「高级 → 继续前往」一样能用"
