#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
#
# clone-rizin.sh — 把 rizin 固定版本的 release tag 浅克隆到 third_party/rizin-src。
#
# 三个构建工作流原来各写一份，而且**只有 build.yml 带重试**：release.yml 与
# test-v11.yml 是裸 `git clone`，一次网络抖动就让整条流水线红。同一个网络动作
# 不该有两种可靠性。这里统一成带重试的版本（成功路径完全不变，失败路径从
# "立即失败"变成"三次 + 15 秒间隔后失败，并给出可操作提示"）。
#
# 【2026-12 改：从"永远取最新 release"改为 pin v0.8.0】
# 原来取最新 release，理由是 rizin master 是移动靶、rz-ghidra 只跟 release。
# 但只要 rizin 一发新版本，native 侧的 ABI 就可能变，而 app/src/main/cpp 是按
# 具体版本适配的 —— 2026-12 的 v0.9.1 就把 rz_diff_bytes_new 从 5 个参数改回
# 4 个（v0.8.0 加的 ignore 回调被去掉），rizin_core.cpp 里按 0.8.0 写的调用
# 立刻编译失败，整条流水线红在 native 构建上。本地验证用的是 v0.8.0，CI 必
# 须和本地说同一个版本，否则"本地能编、CI 编不过"永远无法收敛。
#
# 需要升级 rizin 时：改 RIZIN_TAG，同时改 app/src/main/cpp 里的适配代码，并
# 在本地把 native 全量编一遍验证过再推。可用同名环境变量临时覆盖。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RIZIN_REPO="https://github.com/rizinorg/rizin.git"
DEST="third_party/rizin-src"
ATTEMPTS=3
RIZIN_TAG="${RIZIN_TAG:-v0.8.0}"
PATCH_FILE="$SCRIPT_DIR/../../third_party/patches/rizin-0.8.0-debugger-off-tls.patch"

echo "::notice::Rizin 版本: $RIZIN_TAG"

# 【2026-12 改：修补 -Ddebugger=false 的链接期 undefined symbol】
# rizin v0.8.0 在 debugger 关闭时仍把 linux_heap_glibc.c 的 tcache-per-thread
# 逻辑编进 librz_core，可它引用的 rz_debug_get_tls / rz_debug_native_threads
# 只存在于被裁掉的 native debug 后端（librz/debug/meson.build:24 的
# `if has_debugger`）。链接 binrz/blob/rizin 与 test/unit/* 时必然报
# undefined symbol（c 文件 948/952 行），整步 native 构建红。
# 补丁用 #if DEBUGGER 把这段包起来 —— 无 debugger 时 dbg->threads 恒为 NULL，
# 该分支本就是死代码，语义不变。幂等：重复执行不会二次打补丁。
apply_rizin_patch() {
  local target="$DEST/librz/core/linux_heap_glibc.c"
  [ -f "$PATCH_FILE" ] || return 0
  grep -q "RZIN_DEBUGGER_OFF_TLS" "$target" 2>/dev/null && return 0
  if ! patch -p1 -N --forward -d "$DEST" <"$PATCH_FILE" >/dev/null; then
    echo "::error::failed to apply $(basename "$PATCH_FILE") at $DEST"
    exit 1
  fi
  echo "[ci] applied patch: $(basename "$PATCH_FILE")"
}

if [ -d "$DEST/librz/include" ]; then
  apply_rizin_patch
  echo "[ci] $DEST already present; reusing"
  exit 0
fi

for attempt in $(seq 1 "$ATTEMPTS"); do
  if git clone --depth 1 --branch "$RIZIN_TAG" "$RIZIN_REPO" "$DEST"; then
    echo "[ci] cloned rizin $RIZIN_TAG"
    apply_rizin_patch
    exit 0
  fi
  rm -rf "$DEST"
  if [ "$attempt" -ge "$ATTEMPTS" ]; then
    echo "::error::git clone rizin failed after $ATTEMPTS attempts (network unreachable from this runner; configure a proxy/mirror or pre-populate $DEST)"
    exit 1
  fi
  echo "[ci] rizin clone attempt $attempt failed; retrying in 15s"
  sleep 15
done
