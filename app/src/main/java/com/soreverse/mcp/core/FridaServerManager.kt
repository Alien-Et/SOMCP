// SPDX-License-Identifier: AGPL-3.0-or-later
package com.soreverse.mcp.core

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import org.json.JSONObject

/**
 * frida-server 的导入 / 部署 / 探活。
 *
 * 背景：SOMCP 的 FridaBridge 是自研 DBus 客户端，只负责连 127.0.0.1:27042，
 * 前提是那一端已经有 frida-server 在跑。真正在手机上用时这一步最容易卡住：
 * 版本要和目标架构对上、要推到 /data/local/tmp、要 chmod、su 会话退出后
 * 进程还得活着。这里把"取二进制 → 推送 → 启动 → 探活"收成一个可重复执行的动作。
 *
 * 二选一的来源：
 *  1. 内置：assets 里的官方 arm64 frida-server（版本见 assets/frida-server/version.txt）
 *  2. 用户导入：从设置页选一个 ELF，覆盖内置的那份
 *
 * 内置那份在 APK 里是压缩存储的，必须先解到一个 root 能读的路径才能 cp；
 * 推送完成后立刻删掉缓存副本，不在私有目录留下 80 MB 的重复文件。
 */
class FridaServerManager(private val context: Context) {

    companion object {
        const val REMOTE_PATH = "/data/local/tmp/frida-server"
        const val LOG_PATH = "/data/local/tmp/frida-server.log"
        const val DEFAULT_PORT = 27042
        private const val BUILTIN_ASSET = "frida-server/arm64"
        private const val BUILTIN_VERSION_ASSET = "frida-server/version.txt"
    }

    private val localFile = File(context.filesDir, "frida-server")

    fun localFile(): File = localFile

    fun isImported(): Boolean = localFile.isFile && localFile.length() > 0

    /** 内置二进制自带的版本号（由构建时写入），没有就是 null。 */
    fun builtinVersion(): String? = runCatching {
        context.assets.open(BUILTIN_VERSION_ASSET)
            .bufferedReader().use { it.readText().trim() }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun hasBuiltin(): Boolean = runCatching {
        context.assets.open(BUILTIN_ASSET).close()
        true
    }.getOrDefault(false)

    /**
     * 从 SAF 输入流导入，覆盖内置的那份。
     *
     * 除了落盘，还校验前四个字节是不是 ELF 魔数——选错成 zip / apk 时，
     * 不在这里拦，部署阶段只会得到一句 "not executable"，很难定位。
     */
    fun importFrom(input: InputStream): JSONObject {
        val tmp = File(context.filesDir, "frida-server.tmp")
        val size = tmp.outputStream().use { out -> input.copyTo(out) }
        if (size < 4) {
            tmp.delete()
            throw IllegalArgumentException("file is too small to be an executable")
        }
        val magic = ByteArray(4)
        tmp.inputStream().use { it.read(magic) }
        val isElf = magic[0] == 0x7f.toByte() &&
            magic[1] == 'E'.code.toByte() &&
            magic[2] == 'L'.code.toByte() &&
            magic[3] == 'F'.code.toByte()
        if (!isElf) {
            tmp.delete()
            throw IllegalArgumentException("not an ELF binary (expected a frida-server executable)")
        }
        if (!tmp.renameTo(localFile)) {
            tmp.delete()
            throw IllegalStateException("cannot store frida-server binary")
        }
        return JSONObject()
            .put("imported", true)
            .put("size", size)
            .put("path", localFile.absolutePath)
    }

    fun status(port: Int = DEFAULT_PORT): JSONObject {
        val imported = isImported()
        val builtin = hasBuiltin()
        return JSONObject()
            .put("ok", true)
            .put("imported", imported)
            .put("importedSize", if (imported) localFile.length() else 0L)
            .put("builtin", builtin)
            .put("builtinVersion", builtinVersion() ?: JSONObject.NULL)
            .put(
                "source",
                if (imported) {
                    "imported"
                } else if (builtin) {
                    "builtin"
                } else {
                    "none"
                }
            )
            .put("localPath", localFile.absolutePath)
            .put("remotePath", REMOTE_PATH)
            .put("port", port)
            .put("root", RootShell.isAvailable())
            .put("running", isRunning())
            .put("reachable", isReachable(port))
    }

    /**
     * 推送并启动。幂等：已经在跑就直接返回状态，不会重复起第二个进程
     * （两个 frida-server 抢同一个端口会让连接随机失败）。
     */
    fun deploy(port: Int = DEFAULT_PORT): JSONObject {
        if (!isImported() && !hasBuiltin()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "NO_BINARY")
                .put("message", "No builtin frida-server and none imported.")
        }
        if (!RootShell.isAvailable()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "NO_ROOT")
                .put("message", "su is not available on this device.")
        }
        val source = try {
            stageBinary()
        } catch (error: Exception) {
            return JSONObject()
                .put("ok", false)
                .put("code", "STAGE_FAILED")
                .put("message", error.message ?: "cannot unpack the bundled frida-server")
        }
        // 82 MB 走 su cp，给足时间；超时会 destroyForcibly，不会挂死。
        val push = RootShell.exec(
            "cp ${RootShell.shellQuote(source.absolutePath)} $REMOTE_PATH" +
                " && chmod 755 $REMOTE_PATH",
            120_000L
        )
        if (source != localFile) source.delete()
        if (!push.ok) {
            return JSONObject()
                .put("ok", false)
                .put("code", "PUSH_FAILED")
                .put("message", push.stderr.ifBlank { "cp/chmod failed" })
        }
        if (isRunning()) {
            return status(port).put("note", "frida-server already running")
        }
        // setsid/nohup 是为了让进程活过 su 会话；两者都没有时退回最朴素的 &。
        // 启动命令本身是后台化的，exitCode 不可信，成败交给端口探活判定。
        //
        // 【修复】输出改成重定向到 LOG_PATH，而不是 /dev/null：
        // 之前全丢进黑洞，启动失败时能拿到的只有"端口不通"这一句话，
        // 分不清是 ABI 不对、缺库、还是被 SELinux 拦下。
        val launch = RootShell.exec(
            "setsid $REMOTE_PATH -l 127.0.0.1:$port >$LOG_PATH 2>&1 </dev/null || " +
                "nohup $REMOTE_PATH -l 127.0.0.1:$port >>$LOG_PATH 2>&1 </dev/null &",
            10_000L
        )
        val reachable = waitForPort(port, 16, 500L)
        val result = status(port)
            .put("launched", true)
            .put("launchStderr", launch.stderr.trim())
            .put("reachable", reachable)
        if (!reachable) {
            // 探活失败时把 frida-server 自己的输出带回去，让"端口不通"有下文。
            val log = RootShell.exec("cat $LOG_PATH 2>/dev/null", 5_000L).stdout.trim()
            result.put("remoteLog", log.take(1200))
        }
        return result
    }

    fun stop(): JSONObject {
        val killed = RootShell.exec("pkill -f $REMOTE_PATH", 8_000L)
        return JSONObject()
            .put("ok", true)
            .put("stopped", killed.ok || killed.exitCode == 1)
            .put("stderr", killed.stderr.trim())
    }

    /**
     * 选出这次要推送的那份二进制。
     * 优先级：用户导入 > 内置。内置的在 assets 里是压缩的，先解到 cache 再 cp；
     * 用完由调用方删除，不在私有目录留副本。
     */
    private fun stageBinary(): File {
        if (isImported()) return localFile
        val staged = File(context.cacheDir, "frida-server.staged")
        context.assets.open(BUILTIN_ASSET).use { input ->
            staged.outputStream().use { out -> input.copyTo(out) }
        }
        return staged
    }

    /**
     * 【修复】"进程在跑"曾经恒为真。
     *
     * 原实现是 `pidof frida-server || pgrep -f /data/local/tmp/frida-server`。
     * `pgrep -f` 匹配的是完整命令行，而这条命令本身是
     * `su -c "pidof frida-server || pgrep -f /data/local/tmp/frida-server"` ——
     * 那个 sh 的 cmdline 里就含这个路径，于是 pgrep 永远命中自己，
     * 界面永远显示"进程在跑"，而真正没起来的事实被掩盖成"端口不通"。
     *
     * 现在：先 `pidof`（按进程名精确匹配，不会自匹配）；兜底用 `[f]rida-server`
     * 这种写法 —— 正则里的方括号让命令自己的命令行里不出现完整的
     * "frida-server" 连续串，pgrep 就不会匹配到执行它的那个 shell。
     */
    private fun isRunning(): Boolean {
        val byName = RootShell.exec("pidof frida-server", 5_000L)
        if (byName.stdout.trim().isNotEmpty()) return true
        val byPath = RootShell.exec("pgrep -f '[f]rida-server'", 5_000L)
        return byPath.stdout.trim().isNotEmpty()
    }

    private fun isReachable(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
    }.isSuccess

    private fun waitForPort(port: Int, attempts: Int, intervalMs: Long): Boolean {
        repeat(attempts) {
            if (isReachable(port)) return true
            Thread.sleep(intervalMs)
        }
        return false
    }
}
