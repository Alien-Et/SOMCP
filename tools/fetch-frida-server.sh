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
#
# 注意 `od -An -tx1` 的第一行带**前导空格**（实测输出 " 7f 45 4c 46 ..."），
# 原来写 `grep -q "^7f 45 4c 46"` 永远匹配不到，脚本会在校验处直接 exit 1 ——
# CI 的 "Fetch bundled frida-server" 就是这么挂的。这里先把空白全部剥掉再比。
if ! head -c 20 "$TMP/frida-server" | od -An -tx1 | tr -d ' \n' | grep -q '^7f454c46'; then
    echo "error: not an ELF file" >&2
    exit 1
fi
# b7 00 = EM_AARCH64，防止拿到 x86_64 的包（它的 e_machine 是 3e 00）
if ! head -c 20 "$TMP/frida-server" | od -An -tx1 | tr -d ' \n' | grep -q 'b700'; then
    echo "error: not an aarch64 ELF (e_machine != 0xb7)" >&2
    exit 1
fi

mv "$TMP/frida-server" "$OUT_DIR/arm64"
chmod 644 "$OUT_DIR/arm64"
printf '%s\n' "$VERSION" > "$OUT_DIR/version.txt"
ls -lh "$OUT_DIR"
echo "ok: frida-server $VERSION"
