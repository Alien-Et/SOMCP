#!/bin/sh
# 下载官方 frida-server（Android arm64）到 app/src/main/assets/frida-server/。
#
# 这个二进制有 82 MB，不进 git 仓库（见 .gitignore）。克隆后首次构建前跑一次：
#   sh tools/fetch-frida-server.sh          # 默认 17.30.1
#   sh tools/fetch-frida-server.sh 17.30.2  # 指定版本
#
# 来源：https://github.com/frida/frida/releases
set -eu

VERSION="${1:-17.30.1}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT/app/src/main/assets/frida-server"
URL="https://github.com/frida/frida/releases/download/${VERSION}/frida-server-${VERSION}-android-arm64.xz"

mkdir -p "$OUT_DIR"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "downloading $URL"
curl -L --fail --max-time 600 -o "$TMP/frida-server.xz" "$URL"
xz -d "$TMP/frida-server.xz"

# 只接受 aarch64 的 ELF，防止下错架构
if ! head -c 20 "$TMP/frida-server" | od -An -tx1 | grep -q "^7f 45 4c 46"; then
    echo "error: not an ELF file" >&2
    exit 1
fi

mv "$TMP/frida-server" "$OUT_DIR/arm64"
chmod 644 "$OUT_DIR/arm64"
printf '%s\n' "$VERSION" > "$OUT_DIR/version.txt"
ls -lh "$OUT_DIR"
echo "ok: frida-server $VERSION"
