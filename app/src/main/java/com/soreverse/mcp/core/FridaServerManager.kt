// SPDX-License-Identifier: AGPL-3.0-or-later
package com.soreverse.mcp.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * frida-server 的导入 / 部署 / 探活。
 *
 * 背景：SOMCP 的 FridaBridge 是自研 DBus 客户端，只负责连 127.0.0.1:27042，
 * 前提是那一端已经有 frida-server 在跑。真正在手机上用时这一步最容易卡住：
 * 版本要和目标架构对上、要推到 /data/local/tmp、要 chmod、su 会话退出后
 * 进程还得活着。这里把"导入 → 推送 → 启动 → 探活"收成一个可重复执行的动作。
 *
 * 刻意不内置二进制：包体已经 69 MB，而且需要 root 动态调试的人通常已有
 * 自己那份 frida-server。改为从设置页选文件导入，用户自己控制版本。
 */
class FridaServerManager(private val context: Context) {

    companion object {
        const val REMOTE_PATH = "/data/local/tmp/frida-server"
        const val DEFAULT_PORT = 27042
    }

    private val localFile = File(context.filesDir, "frida-server")

    fun localFile(): File = localFile

    fun isImported(): Boolean = localFile.isFile && localFile.length() > 0

    /**
     * 从 SAF 输入流导入。
     *
     * 除了落盘，还校验前四个字节是不是 ELF 魔数——选错成 zip / apk 时，
     * 如果不在这里拦，部署阶段只会得到一句 "not executable"，很难定位。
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
        return JSONObject()
            .put("ok", true)
            .put("imported", imported)
            .put("importedSize", if (imported) localFile.length() else 0L)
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
        if (!isImported()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "NOT_IMPORTED")
                .put("message", "Import a frida-server binary first.")
        }
        if (!RootShell.isAvailable()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "NO_ROOT")
                .put("message", "su is not available on this device.")
        }
        val push = RootShell.exec(
            "cp ${RootShell.shellQuote(localFile.absolutePath)} $REMOTE_PATH" +
                " && chmod 755 $REMOTE_PATH",
            20_000L
        )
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
        val launch = RootShell.exec(
            "setsid $REMOTE_PATH -l 127.0.0.1:$port >/dev/null 2>&1 </dev/null || " +
                "nohup $REMOTE_PATH -l 127.0.0.1:$port >/dev/null 2>&1 </dev/null &",
            10_000L
        )
        val reachable = waitForPort(port, 12, 500L)
        return status(port)
            .put("launched", true)
            .put("launchStderr", launch.stderr.trim())
            .put("reachable", reachable)
    }

    fun stop(): JSONObject {
        val killed = RootShell.exec("pkill -f $REMOTE_PATH", 8_000L)
        return JSONObject()
            .put("ok", true)
            .put("stopped", killed.ok || killed.exitCode == 1)
            .put("stderr", killed.stderr.trim())
    }

    private fun isRunning(): Boolean {
        val probe = RootShell.exec("pidof frida-server || pgrep -f $REMOTE_PATH", 5_000L)
        return probe.stdout.trim().isNotEmpty()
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
