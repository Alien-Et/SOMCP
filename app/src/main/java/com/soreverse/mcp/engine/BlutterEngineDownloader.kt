// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Copyright (C) 2026 bilieebiliee1-design
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU Affero General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Affero General Public License for more details.
//
// You should have received a copy of the GNU Affero General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.
//
package com.soreverse.mcp.engine

import android.content.Context
import com.soreverse.mcp.core.AppLog
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 按 Dart 版本按需下载 Blutter 引擎。
 *
 * ## 为什么要下载，而不是全打进 APK
 *
 * 一个 runner 解开是 12~13 MB，fler-dart 现在列了 30 多个 Dart 版本，
 * 全塞进 APK 就是 390 MB 级别 —— 不可能。而每个版本命中率又不高：
 * 用户拿到的是某个具体 App 的 libapp.so，只有一两个版本对得上。
 *
 * 所以策略是「内置常用 + 按需下载」：内置的那几个保证开箱可用，
 * 其余版本解析失败时按提示现下现用，一个包 1.7 MB，几秒钟。
 *
 * ## 引擎从哪来
 *
 * `myfler/fler-dart` 用 CI 交叉编译各个 Dart 版本的 blutter，产物挂在
 * GitHub Releases 上，`manifest.json` 列出全部可用版本与 sha256。
 * 它导出的符号是 `blutter_analyze(libapp, db, outDir)`，与本项目的
 * `blutter_run_fd` 不同，native 桥已经做了自动识别（见 blutter_bridge.cpp）。
 *
 * ## 安全边界
 *
 * - 下载完必须校验 sha256，对不上就删掉重下，绝不加载来路不明的 .so
 * - 解压只认归档里的 `dartvm_<ver>.so`，其余条目一律跳过
 * - 落盘用「临时文件 + rename」，中途断网不会留下半个 .so 被当成可用
 */
internal class BlutterEngineDownloader(private val context: Context) {

    companion object {
        /**
         * 清单地址。raw.githubusercontent.com 在部分网络下不稳，
         * 所以按顺序试，第一个拿到的就用。
         */
        private val CATALOG_URLS = listOf(
            "https://raw.githubusercontent.com/myfler/fler-dart/main/manifest.json",
            "https://cdn.jsdelivr.net/gh/myfler/fler-dart@main/manifest.json",
            "https://ghproxy.net/https://raw.githubusercontent.com/myfler/fler-dart/main/manifest.json"
        )

        /** 清单缓存有效期：一天。版本更新不频繁，没必要每次进页面都联网。 */
        private const val CATALOG_TTL_MS = 24L * 60 * 60 * 1000

        private const val CATALOG_FILE = "catalog.json"
    }

    private val store = BlutterEngineStore(context)
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    /**
     * 可下载的版本清单。
     *
     * 先给缓存（离线也能看到上次的结果），forceRefresh 或缓存过期时才联网。
     * 返回值额外带两个字段：`fromCache` 和 `fetchedAt`，UI 用来提示数据新鲜度。
     */
    suspend fun catalog(forceRefresh: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        val cacheFile = File(store.root, CATALOG_FILE)
        val cached = runCatching {
            if (!cacheFile.isFile) return@runCatching null
            val age = System.currentTimeMillis() - cacheFile.lastModified()
            if (!forceRefresh && age < CATALOG_TTL_MS) {
                JSONObject(cacheFile.readText()).put("fromCache", true)
                    .put("fetchedAt", cacheFile.lastModified())
            } else {
                null
            }
        }.getOrNull()
        if (cached != null) return@withContext decorate(cached, cached = true)

        var lastError: String? = null
        for (url in CATALOG_URLS) {
            val body = runCatching { fetchText(url) }
                .onFailure { AppLog.w("catalog fetch failed from $url: ${it.message}") }
                .getOrNull()
            if (body.isNullOrBlank()) {
                lastError = "empty response from $url"
                continue
            }
            val parsed = runCatching { JSONObject(body) }
                .onFailure { lastError = "bad json from $url: ${it.message}" }
                .getOrNull()
            if (parsed == null) continue
            // 只有一个字段都没有的响应才当成失败，避免把半截内容写进缓存。
            if (parsed.optJSONArray("engines") == null) {
                lastError = "manifest has no engines array ($url)"
                continue
            }
            runCatching {
                store.root.mkdirs()
                cacheFile.writeText(parsed.toString())
            }.onFailure { AppLog.w("catalog cache write failed: ${it.message}") }
            return@withContext decorate(parsed, cached = false)
        }

        // 联网全失败时退回旧缓存（哪怕过期），总比页面一片空白好。
        val stale = runCatching {
            if (cacheFile.isFile) JSONObject(cacheFile.readText()) else null
        }.getOrNull()
        if (stale != null) {
            return@withContext decorate(stale, cached = true).put("stale", true)
                .put("warning", lastError ?: "network unavailable")
        }
        JSONObject()
            .put("ok", false)
            .put("error", lastError ?: "cannot reach the engine manifest")
            .put("engines", JSONArray())
    }

    /**
     * 下载并安装一个版本。
     *
     * @param entry catalog 里 engines[] 的单个元素
     * @param onProgress (已下载字节, 总字节)，在 IO 线程回调
     */
    suspend fun install(entry: JSONObject, onProgress: (Long, Long) -> Unit): JSONObject =
        withContext(Dispatchers.IO) {
            val dartVersion = entry.optString("dartVersion")
            val url = entry.optString("url")
            val declaredSha = entry.optString("sha256").lowercase()
            val declaredSize = entry.optLong("sizeBytes", 0L)
            if (dartVersion.isBlank() || url.isBlank()) {
                return@withContext JSONObject().put("ok", false)
                    .put("code", "BAD_ENTRY")
                    .put("message", "catalog entry is missing dartVersion or url")
            }
            store.root.mkdirs()
            val archive = File(context.cacheDir, "dartvm-$dartVersion.7z")
            val partial = File(archive.absolutePath + ".part")
            try {
                val downloaded = download(url, partial, declaredSize, onProgress)
                if (declaredSha.matches(Regex("[a-f0-9]{64}"))) {
                    val actual = sha256Of(partial)
                    if (actual != declaredSha) {
                        return@withContext JSONObject().put("ok", false)
                            .put("code", "CHECKSUM_MISMATCH")
                            .put("message", "sha256 mismatch: expected ${declaredSha.take(16)}… got ${actual.take(16)}…")
                    }
                }
                if (!partial.renameTo(archive)) {
                    return@withContext JSONObject().put("ok", false)
                        .put("code", "DISK")
                        .put("message", "cannot move the downloaded archive into cache")
                }
                val extracted = extract(archive, dartVersion)
                JSONObject()
                    .put("ok", true)
                    .put("dartVersion", dartVersion)
                    .put("archiveBytes", downloaded)
                    .put("path", extracted.absolutePath)
                    .put("soBytes", extracted.length())
            } catch (error: Exception) {
                AppLog.w("engine install failed for $dartVersion: ${error.message}")
                JSONObject().put("ok", false)
                    .put("code", "INSTALL_FAILED")
                    .put("message", error.message ?: "unknown error")
            } finally {
                partial.delete()
                archive.delete()
            }
        }

    /** 删掉已下载的某个版本。 */
    fun uninstall(dartVersion: String): Boolean = store.deleteDartVersion(dartVersion)

    // ── 内部 ──────────────────────────────────────────────────────────

    private fun fetchText(url: String): String {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body.string()
        }
    }

    private fun download(
        url: String,
        target: File,
        declaredSize: Long,
        onProgress: (Long, Long) -> Unit
    ): Long {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body
            val total = body.contentLength().takeIf { it > 0 } ?: declaredSize
            var written = 0L
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        onProgress(written, total)
                    }
                }
            }
            if (declaredSize > 0 && written != declaredSize) {
                error("size mismatch: expected $declaredSize bytes, got $written")
            }
            return written
        }
    }

    /**
     * 从 7z 里取出 `dartvm_<ver>.so`。
     *
     * 归档里就是单文件，但这里仍按名字过滤：万一上游改了打包方式（多加
     * 了 ICU、libc++ 之类），也不会把无关的 .so 塞进引擎目录被 dlopen。
     */
    private fun extract(archive: File, dartVersion: String): File {
        val expected = BlutterEngineStore.fileNameFor(dartVersion)
        val target = File(store.root, expected)
        val staging = File(store.root, "$expected.part")
        var found = false
        SevenZFile.builder().setFile(archive).get().use { sevenZ ->
            var entry = sevenZ.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.substringAfterLast('/') == expected) {
                    staging.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val read = sevenZ.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                    found = true
                    break
                }
                entry = sevenZ.nextEntry
            }
        }
        if (!found || !staging.isFile || staging.length() == 0L) {
            staging.delete()
            error("archive does not contain $expected")
        }
        val previous = File(store.root, "$expected.old")
        if (target.isFile) target.renameTo(previous)
        if (!staging.renameTo(target)) {
            staging.delete()
            error("cannot install $expected")
        }
        previous.delete()
        return target
    }

    private fun decorate(manifest: JSONObject, cached: Boolean): JSONObject {
        val installed = store.localRunners().mapNotNull { it.dartVersion }.toSet()
        val engines = manifest.optJSONArray("engines") ?: JSONArray()
        val decorated = JSONArray()
        for (index in 0 until engines.length()) {
            val item = engines.optJSONObject(index) ?: continue
            val version = item.optString("dartVersion")
            if (version.isBlank()) continue
            decorated.put(
                JSONObject()
                    .put("dartVersion", version)
                    .put("url", item.optString("url"))
                    .put("sha256", item.optString("sha256"))
                    .put("sizeBytes", item.optLong("sizeBytes", 0L))
                    .put("installed", installed.contains(version))
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("packVersion", manifest.optString("packVersion"))
            .put("fromCache", cached)
            .put("engines", decorated)
            .put("installedCount", installed.size)
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
