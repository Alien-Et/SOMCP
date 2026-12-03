// SPDX-License-Identifier: AGPL-3.0-or-later
package com.soreverse.mcp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.soreverse.mcp.engine.BlutterEngineDownloader
import com.soreverse.mcp.engine.BlutterEngineStore
import com.soreverse.mcp.engine.BlutterRunnerRegistry
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Blutter 引擎页。
 *
 * 这一页之前是纯静态文案（"内置 Flutter 3.44.x · Dart 3.12.2"），
 * 加了多少个 runner 都不会变，用户看到的永远是过时的描述。
 * 现在改成从注册表实际读取：内置了什么、下载了什么、还能下什么，一目了然。
 *
 * 「还能下什么」来自 fler-dart 的引擎清单 —— 每个 Dart 版本一个 1.7 MB 的
 * 7z 包，按需下载，不必为了覆盖率把 APK 撑到几百 MB。
 */
@Composable
internal fun SettingsBlutterPage(t: UiText) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registry = remember { BlutterRunnerRegistry(context) }
    val store = remember { BlutterEngineStore(context) }
    val downloader = remember { BlutterEngineDownloader(context) }

    var catalog by remember { mutableStateOf<JSONObject?>(null) }
    var loadingCatalog by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf("") }
    var progressText by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    // 下载/删除后要重新读引擎列表：注册表按目录 mtime 判缓存，
    // 这里加一个自增标记把重组推到下一次读取。
    var reloadTick by remember { mutableStateOf(0) }

    fun refreshCatalog(force: Boolean) {
        if (loadingCatalog) return
        loadingCatalog = true
        scope.launch {
            catalog = runCatching { downloader.catalog(force) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message.orEmpty()) }
            loadingCatalog = false
        }
    }

    LaunchedEffect(Unit) { refreshCatalog(false) }

    // 内置与已下载的 runner 都从同一个注册表来，source 字段区分来源。
    // remember(reloadTick) 是故意的：下载/删除后必须重新读一次，
    // 否则界面还停在旧列表上（注册表本身也不返回新文件）。
    val runners = remember(reloadTick) {
        registry.invalidate()
        registry.runners
    }
    val builtin = runners.filter { it.source == "embedded" }
    val downloaded = runners.filter { it.source != "embedded" }

    PageScroll {
        GlassGroup {
            Column(Modifier.padding(14.dp)) {
                Text(
                    if (t.zh) "内置引擎" else "Embedded engines",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleMedium
                )
                if (builtin.isEmpty()) {
                    Text(
                        if (t.zh) "没有内置引擎" else "No embedded engine",
                        modifier = Modifier.padding(top = 6.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                builtin.forEach { runner ->
                    Column(Modifier.padding(top = 8.dp)) {
                        Text(
                            "Dart ${runner.dartVersion ?: "?"} · ${runner.abi}",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val fl = runner.flutterVersions
                        if (fl.isNotEmpty()) {
                            Text(
                                (if (t.zh) "Flutter " else "Flutter ") + describeRange(fl),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Text(
                    if (t.zh) {
                        "内置引擎随 APK 分发，开箱可用。分析完全在手机本地完成，" +
                            "不需要 Python、网络、ADB 或远端服务。"
                    } else {
                        "Embedded engines ship inside the APK and work offline. Analysis runs " +
                            "entirely on-device without Python, network, ADB, or remote services."
                    },
                    modifier = Modifier.padding(top = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        GlassGroup {
            Column(Modifier.padding(14.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        if (t.zh) "已下载（按需）" else "Downloaded on demand",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        if (t.zh) "占用 ${formatBytes(store.usedBytes())}" else formatBytes(store.usedBytes()),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (downloaded.isEmpty()) {
                    Text(
                        if (t.zh) {
                            "还没有下载任何引擎。分析遇到不支持的 Dart 版本时，在下面的列表里下对应的一版即可。"
                        } else {
                            "No downloaded engine yet. When a snapshot is too new or too old, " +
                                "grab the matching version from the list below."
                        },
                        modifier = Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                downloaded.forEach { runner ->
                    val version = runner.dartVersion.orEmpty()
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                "Dart $version",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                formatBytes(runnerFileSize(runner.libraryName)),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            if (t.zh) "删除" else "Remove",
                            modifier = Modifier
                                .clickable(enabled = installing.isEmpty()) {
                                    val removed = downloader.uninstall(version)
                                    message = if (removed) {
                                        if (t.zh) "已删除 Dart $version" else "Removed Dart $version"
                                    } else {
                                        if (t.zh) "删除失败" else "Remove failed"
                                    }
                                    reloadTick++
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        GlassGroup {
            Column(Modifier.padding(14.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        if (t.zh) "可下载的版本" else "Available to download",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        if (t.zh) "刷新" else "Refresh",
                        modifier = Modifier
                            .clickable(enabled = !loadingCatalog) { refreshCatalog(true) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        color = if (loadingCatalog) {
                            MaterialTheme.colorScheme.outline
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                val data = catalog
                when {
                    data == null && loadingCatalog -> HintText(if (t.zh) "正在获取清单…" else "Loading catalog…")
                    data == null -> HintText(if (t.zh) "清单为空" else "No catalog")
                    !data.optBoolean("ok", true) -> HintText(
                        (if (t.zh) "获取清单失败：" else "Cannot load catalog: ") +
                            data.optString("error")
                    )
                    else -> {
                        val engines = data.optJSONArray("engines") ?: JSONArray()
                        val installedCount = data.optInt("installedCount", 0)
                        Text(
                            (
                                if (t.zh) {
                                    "来源 fler-dart ${data.optString("packVersion")} · 共 ${engines.length()} 个版本"
                                } else {
                                    "fler-dart ${data.optString("packVersion")} · ${engines.length()} versions"
                                }
                                ) +
                                (if (t.zh) " · 已装 $installedCount 个" else " · $installedCount installed") +
                                (if (data.optBoolean("fromCache")) (if (t.zh) "（缓存）" else " (cached)") else ""),
                            modifier = Modifier.padding(top = 8.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                        val shown = if (expanded) engines.length() else minOf(8, engines.length())
                        for (index in 0 until shown) {
                            val item = engines.optJSONObject(index) ?: continue
                            EngineRow(
                                version = item.optString("dartVersion"),
                                sizeBytes = item.optLong("sizeBytes", 0L),
                                installed = item.optBoolean("installed"),
                                busy = installing == item.optString("dartVersion"),
                                enabled = installing.isEmpty(),
                                zh = t.zh,
                                onInstall = {
                                    installing = item.optString("dartVersion")
                                    message = ""
                                    progressText = ""
                                    scope.launch {
                                        val result = downloader.install(item) { done, total ->
                                            progressText = if (total > 0) {
                                                "${(done * 100 / total)}%"
                                            } else {
                                                formatBytes(done)
                                            }
                                        }
                                        installing = ""
                                        progressText = ""
                                        message = if (result.optBoolean("ok")) {
                                            (if (t.zh) "已安装 Dart " else "Installed Dart ") +
                                                result.optString("dartVersion")
                                        } else {
                                            (if (t.zh) "安装失败：" else "Install failed: ") +
                                                result.optString("message")
                                        }
                                        reloadTick++
                                        refreshCatalog(true)
                                    }
                                }
                            )
                        }
                        if (engines.length() > 8) {
                            Text(
                                if (expanded) {
                                    if (t.zh) "收起" else "Collapse"
                                } else {
                                    (if (t.zh) "展开全部 ${engines.length()} 个版本" else "Show all ${engines.length()} versions")
                                },
                                modifier = Modifier
                                    .clickable { expanded = !expanded }
                                    .padding(top = 10.dp, bottom = 2.dp),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                if (installing.isNotBlank()) {
                    Text(
                        (if (t.zh) "正在下载 Dart $installing $progressText" else "Downloading Dart $installing $progressText").trim(),
                        modifier = Modifier.padding(top = 10.dp),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (message.isNotBlank()) {
                    Text(
                        message,
                        modifier = Modifier.padding(top = 10.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        GlassGroup(
            footer = if (t.zh) {
                "引擎来自 myfler/fler-dart 的官方发布包，下载后会校验 sha256。版本必须与目标 APK 的 Dart 快照格式一致，错配只会解析失败，不会给出错误结果。"
            } else {
                "Engines come from myfler/fler-dart releases and are sha256-verified after download. " +
                    "The version must match the target snapshot format; a mismatch fails the analysis instead of returning wrong data."
            }
        ) {
            Column(Modifier.padding(14.dp)) {
                Text(
                    if (t.zh) "兼容性规则" else "Compatibility",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    if (t.zh) {
                        "分析启动时按 snapshot hash 匹配引擎，其次按 engine revision，最后才看 Dart 版本号。" +
                            "同一个 snapshot hash 覆盖一整个小版本系列（例如 Dart 3.10.0~3.10.9 共用一份快照格式），" +
                            "所以下载 3.10.7 的引擎就能解析 3.10.5 的包。"
                    } else {
                        "Runners are matched by snapshot hash first, then engine revision, then Dart version. " +
                            "One snapshot hash covers a whole minor family (Dart 3.10.0 to 3.10.9 share one format), " +
                            "so a 3.10.7 engine can parse a 3.10.5 snapshot."
                    },
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun EngineRow(version: String, sizeBytes: Long, installed: Boolean, busy: Boolean, enabled: Boolean, zh: Boolean, onInstall: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Text("Dart $version", style = MaterialTheme.typography.bodyMedium)
            Text(
                formatBytes(sizeBytes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
        Text(
            when {
                busy -> "…"
                installed -> if (zh) "已装" else "Installed"
                else -> if (zh) "下载" else "Download"
            },
            modifier = Modifier
                .clickable(enabled = enabled && !installed && !busy) { onInstall() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            color = when {
                installed -> MaterialTheme.colorScheme.onSurfaceVariant
                enabled -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.outline
            },
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall
    )
}

/** "3.44.2 … 3.44.7" 之类压缩成区间显示，避免一长串占三行。 */
private fun describeRange(versions: List<String>): String {
    if (versions.isEmpty()) return ""
    val sorted = versions.sortedWith(BlutterVersionOrder)
    return if (sorted.size <= 3) sorted.joinToString(", ") else "${sorted.first()} ~ ${sorted.last()}"
}

/** 数字感知排序，避免 3.10 排在 3.9 后面这种字典序问题。 */
private val BlutterVersionOrder = Comparator<String> { left, right ->
    val a = left.split('.', '-')
    val b = right.split('.', '-')
    for (index in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrNull(index)?.toIntOrNull()
        val y = b.getOrNull(index)?.toIntOrNull()
        if (x != null && y != null) {
            if (x != y) return@Comparator x.compareTo(y)
        } else {
            val result = a.getOrNull(index).orEmpty().compareTo(b.getOrNull(index).orEmpty())
            if (result != 0) return@Comparator result
        }
    }
    0
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
}

private fun runnerFileSize(path: String): Long = runCatching {
    val file = java.io.File(path)
    if (file.isFile) file.length() else 0L
}.getOrDefault(0L)
